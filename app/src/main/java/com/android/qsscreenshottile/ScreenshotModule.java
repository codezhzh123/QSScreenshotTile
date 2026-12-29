package com.android.qsscreenshottile;

import android.content.Context;
import android.content.res.Resources;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import io.github.libxposed.api.XposedModule;

/**
 * LSPosed entry point. Runs inside com.android.systemui and adds a Screenshot Quick Settings
 * tile on top of the stock legacy QS tile pipeline. All SystemUI types are accessed via reflection.
 */
public class ScreenshotModule extends XposedModule {
    private static final String TAG = "QSScreenshotTile";
    private static final String SYSTEMUI = "com.android.systemui";
    private static final String TILE = "screenshot";
    private static final String PREFERRED_DONOR = "screenrecord";
    // Fallback resource ids for PixelOS 17 (Android 17), resolved by name first.
    private static final int LABEL_FALLBACK = 0x7f130ac9; // quick_settings_screen_capture_label
    private static final int ICON_FALLBACK = 0x7f08064d;  // ic_global_actions_screenshot
    private static final long SCREENSHOT_DELAY = 500L;
    private static final long COLLAPSE_TIMEOUT = 1200L;
    // Android 17 ScreenshotHelper.takeScreenshot(type, source, handler, callback).
    private static final int SCREENSHOT_TYPE_FULLSCREEN = 1;
    // WindowManager.ScreenshotSource.SCREENSHOT_SCREEN_CAPTURE_UI.
    private static final int SCREENSHOT_SOURCE_SCREEN_CAPTURE_UI = 7;

    private ClassLoader classLoader;
    private String processName;

    private Class<?> tileSpecClass;
    private Object tileSpecCompanion;
    private Object systemCategory;
    private Method tileSpecCreate;
    private Method tileSpecGetSpec;
    private Method setTileSpec;
    private Method loadResourceIcon;
    private Field tileSpecField;

    private volatile Resources systemUiResources;
    private volatile int labelRes;
    private volatile int iconRes;
    private volatile Object tileConfig;
    private volatile Object shadeController;
    private volatile Object screenshotHelper;
    private Method takeScreenshot;
    private final Set<Class<?>> hookedTileClasses = ConcurrentHashMap.newKeySet();

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        processName = param.getProcessName();
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!SYSTEMUI.equals(param.getPackageName())
                || (processName != null && !SYSTEMUI.equals(processName))) {
            return;
        }
        classLoader = param.getClassLoader();
        try {
            resolveHostClasses();
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Unable to resolve SystemUI classes", t);
            return;
        }

        hookSafely("QSFactoryImpl", this::hookQsFactory);
        hookSafely("QSTileImpl click", this::hookTileClicks);
        hookSafely("TilesSettingConverter", this::hookTilesSettingConverter);
        hookSafely("StockTilesRepository", this::hookStockTilesRepository);
        hookSafely("QSTileConfigProviderImpl", this::hookTileConfigProvider);
        hookSafely("EditTileData", this::hookEditTileData);
    }

    private void resolveHostClasses() throws Throwable {
        Class<?> tileImpl = loadClass("com.android.systemui.qs.tileimpl.QSTileImpl");
        tileSpecClass = loadClass("com.android.systemui.qs.pipeline.shared.TileSpec");
        tileSpecField = require(findField(tileImpl, "mTileSpec"), "QSTileImpl.mTileSpec");
        tileSpecCompanion = tileSpecClass.getField("Companion").get(null);
        tileSpecCreate = require(findMethod(loadClass(
                "com.android.systemui.qs.pipeline.shared.TileSpec$Companion"), "create", String.class),
                "TileSpec.Companion.create");
        tileSpecGetSpec = require(findMethod(tileSpecClass, "getSpec"), "TileSpec.getSpec");
        setTileSpec = require(findMethod(tileImpl, "setTileSpec", String.class),
                "QSTileImpl.setTileSpec");
        loadResourceIcon = require(findMethod(tileImpl, "maybeLoadResourceIcon",
                int.class, Context.class), "QSTileImpl.maybeLoadResourceIcon");
        systemCategory = loadClass("com.android.systemui.qs.shared.model.TileCategory")
                .getField("PROVIDED_BY_SYSTEM_APP").get(null);
    }

    private interface HookAction {
        void run() throws Throwable;
    }

    private void hookSafely(String name, HookAction action) {
        try {
            action.run();
            log(Log.INFO, TAG, "Hooked " + name);
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Failed to hook " + name, t);
        }
    }

    private void hookQsFactory() throws Throwable {
        Class<?> factory = loadClass("com.android.systemui.qs.tileimpl.QSFactoryImpl");
        Method create = factory.getDeclaredMethod("createTile", String.class);
        Field tileMap = require(findField(factory, "mTileMap"), "QSFactoryImpl.mTileMap");

        hook(create).intercept(chain -> {
            if (!TILE.equals(chain.getArg(0))) return chain.proceed();
            try {
                String donor = chooseDonor(tileMap.get(chain.getThisObject()));
                if (donor == null) {
                    log(Log.ERROR, TAG, "No donor tile found in QSFactoryImpl.mTileMap");
                    return null;
                }
                Object tile = chain.proceed(new Object[]{donor});
                if (tile == null) {
                    log(Log.ERROR, TAG, "Failed to create donor tile " + donor);
                    return null;
                }
                setTileSpec.invoke(tile, TILE);
                hookTileStateUpdater(tile.getClass());
                captureShadeController(tile);
                return tile;
            } catch (Throwable t) {
                log(Log.ERROR, TAG, "Failed to create screenshot tile", t);
                return null;
            }
        });
    }

    private String chooseDonor(Object value) {
        if (!(value instanceof Map)) return null;
        Map<?, ?> tiles = (Map<?, ?>) value;
        if (tiles.containsKey(PREFERRED_DONOR)) return PREFERRED_DONOR;
        for (Object key : tiles.keySet()) {
            if (key instanceof String) {
                String spec = (String) key;
                if (!TILE.equals(spec) && !spec.startsWith("custom(")) return spec;
            }
        }
        return null;
    }

    private void captureShadeController(Object tile) {
        if (shadeController != null) return;
        try {
            Object panel = readField(tile, "mPanelInteractor");
            Object controller = panel == null ? null : readField(panel, "shadeController");
            if (controller != null) shadeController = controller;
        } catch (Throwable ignored) {
        }
    }

    private void hookTileStateUpdater(Class<?> tileClass) {
        if (!hookedTileClasses.add(tileClass)) return;
        Method update = findMethodByArity(tileClass, "handleUpdateState", 2);
        if (update == null || Modifier.isAbstract(update.getModifiers())) {
            hookedTileClasses.remove(tileClass);
            log(Log.WARN, TAG, "No concrete handleUpdateState on " + tileClass.getName());
            return;
        }
        try {
            hook(update).intercept(chain -> {
                Object result = chain.proceed();
                try {
                    Object tile = chain.getThisObject();
                    if (isScreenshotTile(tile)) {
                        applyScreenshotState(chain.getArg(0), (Context) readField(tile, "mContext"));
                    }
                } catch (Throwable t) {
                    log(Log.ERROR, TAG, "Failed to update screenshot tile state", t);
                }
                return result;
            });
        } catch (Throwable t) {
            hookedTileClasses.remove(tileClass);
            log(Log.ERROR, TAG, "Failed to hook tile state", t);
        }
    }

    private void applyScreenshotState(Object state, Context context) {
        if (state == null || context == null) return;
        Resources res = context.getResources();
        int labelId = resource(res, "string", "quick_settings_screen_capture_label", LABEL_FALLBACK);
        int iconId = resource(res, "drawable", "ic_global_actions_screenshot", ICON_FALLBACK);
        CharSequence title;
        try {
            title = res.getString(labelId);
        } catch (Throwable ignored) {
            title = "Screenshot";
        }

        setField(state, "spec", TILE);
        setField(state, "label", title);
        setField(state, "contentDescription", title);
        setField(state, "secondaryLabel", null);
        setField(state, "dualLabelContentDescription", null);
        setField(state, "stateDescription", null);
        setField(state, "state", 1); // QSTile.STATE_INACTIVE
        setField(state, "dualTarget", false);
        setField(state, "handlesLongClick", false);
        setField(state, "hasLongClickEffect", false);
        setField(state, "handlesSecondaryClick", false);
        setField(state, "expandedAccessibilityClassName", null);
        setField(state, "disabledByPolicy", false);
        setField(state, "isTransient", false);
        setField(state, "iconSupplier", null);
        setField(state, "sideViewCustomDrawable", null);

        try {
            Object icon = loadResourceIcon.invoke(null, iconId, context);
            if (icon != null) setField(state, "icon", icon);
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Failed to load screenshot tile icon", t);
        }
    }

    private void hookTileClicks() throws Throwable {
        Class<?> tileImpl = loadClass("com.android.systemui.qs.tileimpl.QSTileImpl");
        for (String name : new String[]{"click", "longClick", "secondaryClick"}) {
            Method method = findMethodByArity(tileImpl, name, 1);
            if (method == null) continue;
            final boolean primary = "click".equals(name);
            hook(method).intercept(chain -> {
                Object tile = chain.getThisObject();
                if (!isScreenshotTile(tile)) return chain.proceed();
                if (primary) {
                    try {
                        performScreenshotAction((Context) readField(tile, "mContext"));
                    } catch (Throwable t) {
                        log(Log.ERROR, TAG, "Failed to read tile context", t);
                    }
                }
                return null;
            });
        }
    }

    private boolean isScreenshotTile(Object tile) {
        try {
            return tile != null && TILE.equals(tileSpecField.get(tile));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void hookTilesSettingConverter() throws Throwable {
        Class<?> converter = loadClass(
                "com.android.systemui.qs.pipeline.data.repository.TilesSettingConverter");
        hook(converter.getDeclaredMethod("toTilesList", String.class)).intercept(chain -> {
            Object result = chain.proceed();
            return result instanceof List && !((List<?>) result).isEmpty()
                    ? ensureTileInList((List<?>) result) : result;
        });
        hook(converter.getDeclaredMethod("toTilesSet", String.class)).intercept(chain -> {
            Object result = chain.proceed();
            if (!(result instanceof Set) || ((Set<?>) result).isEmpty()
                    || containsTile((Collection<?>) result)) {
                return result;
            }
            Set<Object> copy = new LinkedHashSet<>((Set<?>) result);
            Object spec = createTileSpec();
            if (spec != null) copy.add(spec);
            return copy;
        });
    }

    private List<?> ensureTileInList(List<?> source) {
        int existing = -1;
        for (int i = 0; i < source.size(); i++) {
            if (TILE.equals(specOf(source.get(i)))) {
                existing = i;
                break;
            }
        }
        // Keep the tile where the user placed it as long as it is on the first page.
        if (existing == 0 || existing == 1) return source;
        Object spec = existing < 0 ? createTileSpec() : source.get(existing);
        if (spec == null) return source;
        List<Object> copy = new ArrayList<>(source.size() + 1);
        for (Object item : source) {
            if (!TILE.equals(specOf(item))) copy.add(item);
        }
        // Position 1 keeps the first tile (usually the large Internet tile) untouched.
        copy.add(Math.min(1, copy.size()), spec);
        return copy;
    }

    private boolean containsTile(Collection<?> tiles) {
        for (Object item : tiles) {
            if (TILE.equals(specOf(item))) return true;
        }
        return false;
    }

    private void hookStockTilesRepository() throws Throwable {
        Class<?> repo = loadClass(
                "com.android.systemui.qs.panels.data.repository.StockTilesRepository");
        Constructor<?> constructor = repo.getDeclaredConstructor(Resources.class);
        Field stockTiles = require(findField(repo, "stockTiles"), "StockTilesRepository.stockTiles");

        hook(constructor).intercept(chain -> {
            Object resources = chain.getArg(0);
            Object result = chain.proceed();
            if (resources instanceof Resources) systemUiResources = (Resources) resources;
            try {
                Object list = stockTiles.get(chain.getThisObject());
                if (list instanceof List && !containsTile((List<?>) list)) {
                    Object spec = createTileSpec();
                    if (spec != null) {
                        @SuppressWarnings("unchecked")
                        List<Object> tiles = (List<Object>) list;
                        tiles.add(spec);
                    }
                }
            } catch (Throwable t) {
                log(Log.ERROR, TAG, "Failed to extend stock tiles", t);
            }
            return result;
        });
    }

    private void hookTileConfigProvider() throws Throwable {
        Class<?> provider = loadClass(
                "com.android.systemui.qs.tiles.base.shared.model.QSTileConfigProviderImpl");
        Class<?> eventLogger = loadClass("com.android.systemui.qs.QsEventLoggerImpl");
        Constructor<?> constructor = provider.getDeclaredConstructor(Map.class, eventLogger);

        hook(constructor).intercept(chain -> {
            Object original = chain.getArg(0);
            Object config = getOrCreateTileConfig();
            if (!(original instanceof Map) || config == null) return chain.proceed();
            Map<Object, Object> copy = new LinkedHashMap<>((Map<?, ?>) original);
            copy.put(TILE, config);
            return chain.proceed(new Object[]{copy, chain.getArg(1)});
        });

        Method hasConfig = require(findMethod(provider, "hasConfig", String.class),
                "QSTileConfigProviderImpl.hasConfig");
        Method getConfig = require(findMethod(provider, "getConfig", String.class),
                "QSTileConfigProviderImpl.getConfig");
        hook(hasConfig).intercept(chain -> TILE.equals(chain.getArg(0))
                ? true : chain.proceed());
        hook(getConfig).intercept(chain -> {
            if (TILE.equals(chain.getArg(0))) {
                Object config = getOrCreateTileConfig();
                if (config != null) return config;
            }
            return chain.proceed();
        });
    }

    private Object getOrCreateTileConfig() {
        Object config = tileConfig;
        if (config != null) return config;
        synchronized (this) {
            if (tileConfig != null) return tileConfig;
            try {
                Resources res = systemUiResources;
                int icon = resource(res, "drawable", "ic_global_actions_screenshot", ICON_FALLBACK);
                int label = resource(res, "string", "quick_settings_screen_capture_label", LABEL_FALLBACK);

                Class<?> uiConfig = loadClass(
                        "com.android.systemui.qs.tiles.base.shared.model.QSTileUIConfig$Resource");
                Object ui = uiConfig.getDeclaredConstructor(int.class, int.class)
                        .newInstance(icon, label);
                Class<?> instanceId = loadClass("com.android.internal.logging.InstanceId");
                Method fakeId = findMethod(instanceId, "fakeInstanceId", int.class);
                Object id = fakeId == null ? null : fakeId.invoke(null, -1);

                Class<?> configClass = loadClass(
                        "com.android.systemui.qs.tiles.base.shared.model.QSTileConfig");
                Class<?> uiBase = loadClass(
                        "com.android.systemui.qs.tiles.base.shared.model.QSTileUIConfig");
                Class<?> policy = loadClass(
                        "com.android.systemui.qs.tiles.base.shared.model.QSTilePolicy");
                Constructor<?> ctor = configClass.getDeclaredConstructor(tileSpecClass, uiBase,
                        instanceId, systemCategory.getClass(), String.class, policy, int.class);
                // Kotlin default arguments: metricsSpec=spec, NoRestrictions, auto-remove=true.
                tileConfig = ctor.newInstance(createTileSpec(), ui, id, systemCategory,
                        null, null, 0x70);
            } catch (Throwable t) {
                log(Log.ERROR, TAG, "Failed to create tile config", t);
            }
            return tileConfig;
        }
    }

    private void hookEditTileData() throws Throwable {
        Class<?> editData = loadClass("com.android.systemui.qs.panels.shared.model.EditTileData");
        Class<?> icon = loadClass("com.android.systemui.common.shared.model.Icon");
        Class<?> text = loadClass("com.android.systemui.common.shared.model.Text");
        Class<?> textLoaded = loadClass("com.android.systemui.common.shared.model.Text$Loaded");
        Class<?> iconLoaded = loadClass("com.android.systemui.common.shared.model.Icon$Loaded");
        Constructor<?> constructor = editData.getDeclaredConstructor(
                tileSpecClass, icon, text, textLoaded, iconLoaded, systemCategory.getClass());

        hook(constructor).intercept(chain -> {
            Object spec = chain.getArg(0);
            if (!TILE.equals(specOf(spec))) return chain.proceed();
            try {
                Resources res = systemUiResources;
                int iconId = resource(res, "drawable", "ic_global_actions_screenshot", ICON_FALLBACK);
                int labelId = resource(res, "string", "quick_settings_screen_capture_label",
                        LABEL_FALLBACK);
                return chain.proceed(new Object[]{spec, createResourceIcon(iconId, labelId),
                        createResourceText(labelId), null, null, systemCategory});
            } catch (Throwable t) {
                log(Log.ERROR, TAG, "Failed to customize edit tile", t);
                return chain.proceed();
            }
        });
    }

    private Object createResourceIcon(int icon, int label) throws Throwable {
        Class<?> description = loadClass(
                "com.android.systemui.common.shared.model.ContentDescription");
        Class<?> descriptionResource = loadClass(
                "com.android.systemui.common.shared.model.ContentDescription$Resource");
        Object desc = descriptionResource.getDeclaredConstructor(int.class).newInstance(label);
        Class<?> iconResource = loadClass(
                "com.android.systemui.common.shared.model.Icon$Resource");
        return iconResource.getDeclaredConstructor(int.class, description).newInstance(icon, desc);
    }

    private Object createResourceText(int label) throws Throwable {
        return loadClass("com.android.systemui.common.shared.model.Text$Resource")
                .getDeclaredConstructor(int.class).newInstance(label);
    }

    private void performScreenshotAction(Context context) {
        if (context == null) {
            log(Log.ERROR, TAG, "Screenshot tile has no context");
            return;
        }
        Context application = context.getApplicationContext();
        final Context app = application == null ? context : application;
        final Handler handler = new Handler(Looper.getMainLooper());
        final AtomicBoolean fired = new AtomicBoolean();
        final Runnable capture = () -> {
            if (fired.compareAndSet(false, true)) requestScreenshot(app, handler);
        };

        Object shade = shadeController;
        if (shade != null) {
            try {
                Method collapse = findMethod(shade.getClass(), "postAnimateCollapseShade");
                Field field = findField(shade.getClass(), "postCollapseActions");
                Object value = field == null ? null : field.get(shade);
                if (collapse != null && value instanceof ArrayList) {
                    @SuppressWarnings("unchecked")
                    ArrayList<Runnable> actions = (ArrayList<Runnable>) value;
                    Runnable queued = () -> handler.post(capture);
                    synchronized (actions) {
                        actions.add(queued);
                    }
                    try {
                        collapse.invoke(shade);
                        handler.postDelayed(() -> {
                            boolean pending;
                            synchronized (actions) {
                                pending = actions.remove(queued);
                            }
                            if (pending) capture.run();
                        }, COLLAPSE_TIMEOUT);
                        return;
                    } catch (Throwable t) {
                        synchronized (actions) {
                            actions.remove(queued);
                        }
                        log(Log.WARN, TAG, "postAnimateCollapseShade failed", t);
                    }
                }
            } catch (Throwable t) {
                log(Log.WARN, TAG, "ShadeController collapse failed", t);
            }
        }

        try {
            Object statusBar = app.getSystemService(Context.STATUS_BAR_SERVICE);
            if (statusBar != null) {
                Method collapse = findMethod(statusBar.getClass(), "collapsePanels");
                if (collapse != null) collapse.invoke(statusBar);
            }
        } catch (Throwable t) {
            log(Log.WARN, TAG, "collapsePanels failed", t);
        }
        handler.postDelayed(capture, SCREENSHOT_DELAY);
    }

    private void requestScreenshot(Context context, Handler handler) {
        try {
            Class<?> helperClass = loadClass("com.android.internal.util.ScreenshotHelper");
            Object helper = screenshotHelper;
            if (helper == null) {
                Constructor<?> constructor = helperClass.getDeclaredConstructor(Context.class);
                constructor.setAccessible(true);
                helper = constructor.newInstance(context);
                screenshotHelper = helper;
            }
            if (takeScreenshot == null) {
                takeScreenshot = require(findMethod(helperClass, "takeScreenshot",
                        int.class, int.class, Handler.class, Consumer.class),
                        "ScreenshotHelper.takeScreenshot");
            }
            takeScreenshot.invoke(helper, SCREENSHOT_TYPE_FULLSCREEN,
                    SCREENSHOT_SOURCE_SCREEN_CAPTURE_UI, handler, null);
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Failed to request screenshot", t);
        }
    }

    private int resource(Resources resources, String type, String name, int fallback) {
        boolean isString = "string".equals(type);
        int cached = isString ? labelRes : iconRes;
        if (cached != 0) return cached;
        int id = resources == null ? 0 : resources.getIdentifier(name, type, SYSTEMUI);
        if (id == 0) return fallback;
        if (isString) labelRes = id;
        else iconRes = id;
        return id;
    }

    private Object createTileSpec() {
        try {
            return tileSpecCreate.invoke(tileSpecCompanion, TILE);
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "TileSpec.create failed", t);
            return null;
        }
    }

    private String specOf(Object spec) {
        try {
            Object value = spec == null ? null : tileSpecGetSpec.invoke(spec);
            return value instanceof String ? (String) value : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private Class<?> loadClass(String name) throws ClassNotFoundException {
        return Class.forName(name, false, classLoader);
    }

    private static <T> T require(T value, String name) throws NoSuchFieldException {
        if (value == null) throw new NoSuchFieldException(name);
        return value;
    }

    private static Object readField(Object target, String name) throws IllegalAccessException {
        Field field = findField(target.getClass(), name);
        if (field == null) {
            throw new NoSuchFieldError(target.getClass().getName() + "." + name);
        }
        return field.get(target);
    }

    private static void setField(Object target, String name, Object value) {
        Field field = findField(target.getClass(), name);
        if (field == null) return;
        try {
            field.set(target, value);
        } catch (Throwable ignored) {
        }
    }

    private static Field findField(Class<?> type, String name) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Field field = c.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    private static Method findMethod(Class<?> type, String name, Class<?>... params) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Method method = c.getDeclaredMethod(name, params);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException ignored) {
            }
        }
        for (Class<?> iface : type.getInterfaces()) {
            try {
                Method method = iface.getMethod(name, params);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private static Method findMethodByArity(Class<?> type, String name, int arity) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            for (Method method : c.getDeclaredMethods()) {
                if (method.getName().equals(name) && method.getParameterCount() == arity) {
                    method.setAccessible(true);
                    return method;
                }
            }
        }
        return null;
    }
}
