package com.android.qsscreenshottile;

import android.content.Context;
import android.content.res.Resources;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * LSPosed entry point. Runs inside com.android.systemui and adds a "Screenshot" Quick Settings
 * tile on top of the stock legacy QS tile pipeline.
 *
 * <p>Everything that belongs to SystemUI is accessed through reflection because the module's
 * class loader cannot be expected to link against SystemUI's classes directly.</p>
 */
public class ScreenshotModule extends XposedModule {
    private static final String TAG = "QSScreenshotTile";
    private static final String SYSTEMUI_PACKAGE = "com.android.systemui";
    private static final String TILE_SPEC = "screenshot";

    // Fallback resource ids for PixelOS 17 (Android 17). They are resolved by name at runtime
    // first so that the module keeps working when resources move around.
    private static final int FALLBACK_LABEL_RES = 0x7f130ac9; // quick_settings_screen_capture_label
    private static final int FALLBACK_ICON_RES = 0x7f08064d;  // ic_global_actions_screenshot
    private static final long FALLBACK_SCREENSHOT_DELAY_MS = 500L;
    private static final long POST_COLLAPSE_TIMEOUT_MS = 1200L;

    // Donor tiles, checked in order. A donor is a real stock tile that gets instantiated by
    // QSFactoryImpl and then re-labelled as our screenshot tile.
    private static final String[] PREFERRED_DONORS = {
            "screenrecord", "flashlight", "dark", "night", "inversion", "colorinversion",
            "camera", "cameratoggle", "location", "qr_code_scanner", "saver", "airplane",
            "rotation", "battery", "dnd", "alarm", "controls", "work", "hotspot"
    };

    private ClassLoader mClassLoader;
    private String mProcessName;
    private Handler mMainHandler;

    // Resolved SystemUI / framework classes and members.
    private Class<?> mTileSpecClass;
    private Object mTileSpecCompanion;
    private Method mTileSpecCreate;
    private Method mTileSpecGetSpec;
    private Class<?> mTileImplClass;
    private Field mTileSpecField;
    private Method mMaybeLoadResourceIcon;

    // Cached resources / state.
    private volatile Resources mSystemUiResources;
    private volatile int mLabelRes;
    private volatile int mIconRes;
    private volatile Object mTileConfig;
    private volatile Object mShadeController;
    private volatile Object mScreenshotHelper;

    private final Set<Class<?>> mHookedTileClasses = ConcurrentHashMap.newKeySet();

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        mProcessName = param.getProcessName();
        log(Log.INFO, TAG, "Loaded module in " + mProcessName
                + " (" + getFrameworkName() + " " + getFrameworkVersion() + ")");
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!SYSTEMUI_PACKAGE.equals(param.getPackageName())) {
            return;
        }
        if (mProcessName != null && !SYSTEMUI_PACKAGE.equals(mProcessName)) {
            // Secondary processes (e.g. :screenshot) do not host Quick Settings.
            log(Log.INFO, TAG, "Skipping secondary process " + mProcessName);
            return;
        }
        mClassLoader = param.getClassLoader();
        mMainHandler = new Handler(Looper.getMainLooper());
        try {
            resolveHostClasses();
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Unable to resolve SystemUI classes", t);
            return;
        }
        installHooks();
    }

    // ---------------------------------------------------------------------------------------------
    // Hook installation
    // ---------------------------------------------------------------------------------------------

    private void resolveHostClasses() throws Throwable {
        mTileImplClass = loadClass("com.android.systemui.qs.tileimpl.QSTileImpl");
        mTileSpecClass = loadClass("com.android.systemui.qs.pipeline.shared.TileSpec");

        mTileSpecField = findField(mTileImplClass, "mTileSpec");

        Class<?> companionClass = loadClass("com.android.systemui.qs.pipeline.shared.TileSpec$Companion");
        mTileSpecCompanion = mTileSpecClass.getField("Companion").get(null);
        mTileSpecCreate = companionClass.getDeclaredMethod("create", String.class);
        mTileSpecCreate.setAccessible(true);
        mTileSpecGetSpec = findMethod(mTileSpecClass, "getSpec");

        mMaybeLoadResourceIcon = mTileImplClass.getDeclaredMethod(
                "maybeLoadResourceIcon", int.class, Context.class);
        mMaybeLoadResourceIcon.setAccessible(true);
    }

    private void installHooks() {
        hookSafely("QSFactoryImpl.createTile", this::hookQsFactory);
        hookSafely("QSTileImpl click/longClick/secondaryClick", this::hookTileClicks);
        hookSafely("TilesSettingConverter", this::hookTilesSettingConverter);
        hookSafely("StockTilesRepository", this::hookStockTilesRepository);
        hookSafely("QSTileConfigProviderImpl", this::hookTileConfigProvider);
        hookSafely("EditTileData", this::hookEditTileData);
    }

    private void hookSafely(String name, HookInstaller installer) {
        try {
            installer.install();
            log(Log.INFO, TAG, "Hooked " + name);
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Failed to hook " + name, t);
        }
    }

    private interface HookInstaller {
        void install() throws Throwable;
    }

    /**
     * Replaces QSFactoryImpl.createTile("screenshot") with a donor tile created through the
     * original factory, then re-targets that tile to our spec.
     */
    private void hookQsFactory() throws Throwable {
        Class<?> factoryClass = loadClass("com.android.systemui.qs.tileimpl.QSFactoryImpl");
        Method createTile = factoryClass.getDeclaredMethod("createTile", String.class);
        Field tileMapField = factoryClass.getDeclaredField("mTileMap");
        tileMapField.setAccessible(true);

        hook(createTile).intercept(chain -> {
            String spec = (String) chain.getArg(0);
            if (!TILE_SPEC.equals(spec)) {
                return chain.proceed();
            }
            Object tile = null;
            try {
                Object factory = chain.getThisObject();
                String donor = chooseDonorSpec(tileMapField.get(factory));
                if (donor == null) {
                    log(Log.ERROR, TAG, "No donor tile spec found in QSFactoryImpl.mTileMap");
                    return null;
                }
                tile = chain.proceed(new Object[]{donor});
                if (tile == null) {
                    log(Log.ERROR, TAG, "Donor tile '" + donor + "' could not be created");
                    return null;
                }
                setTileSpec(tile, TILE_SPEC);
                hookTileStateUpdater(tile.getClass());
                captureShadeControllerFromTile(tile);
                log(Log.INFO, TAG, "Created screenshot tile (donor=" + donor + ")");
            } catch (Throwable t) {
                log(Log.ERROR, TAG, "Failed to create screenshot tile", t);
            }
            return tile;
        });
    }

    private String chooseDonorSpec(Object tileMapObject) {
        if (!(tileMapObject instanceof Map)) {
            return null;
        }
        Map<?, ?> tileMap = (Map<?, ?>) tileMapObject;
        for (String candidate : PREFERRED_DONORS) {
            if (tileMap.containsKey(candidate)) {
                return candidate;
            }
        }
        for (Object key : tileMap.keySet()) {
            if (key instanceof String) {
                String candidate = (String) key;
                if (!TILE_SPEC.equals(candidate) && !candidate.startsWith("custom(")) {
                    return candidate;
                }
            }
        }
        return null;
    }

    private void setTileSpec(Object tile, String spec) throws Throwable {
        Method setTileSpec = findMethod(mTileImplClass, "setTileSpec", String.class);
        if (setTileSpec == null) {
            throw new NoSuchMethodException("QSTileImpl.setTileSpec(String)");
        }
        setTileSpec.invoke(tile, spec);
    }

    /**
     * Hooks handleUpdateState on the donor tile class once and overwrites the state for tiles
     * whose spec is "screenshot". Runs after the original method so all fields are ours.
     */
    private void hookTileStateUpdater(Class<?> tileClass) {
        if (!mHookedTileClasses.add(tileClass)) {
            return;
        }
        Method handleUpdateState = findTwoArgMethod(tileClass, "handleUpdateState");
        if (handleUpdateState == null) {
            mHookedTileClasses.remove(tileClass);
            log(Log.WARN, TAG, "No handleUpdateState on " + tileClass.getName());
            return;
        }
        try {
            hook(handleUpdateState).intercept(chain -> {
                Object result = chain.proceed();
                try {
                    Object tile = chain.getThisObject();
                    if (isScreenshotTile(tile)) {
                        Object state = chain.getArg(0);
                        Context context = (Context) getField(tile, "mContext");
                        applyScreenshotState(state, context);
                    }
                } catch (Throwable t) {
                    log(Log.ERROR, TAG, "Failed to apply screenshot tile state", t);
                }
                return result;
            });
            log(Log.INFO, TAG, "Hooked handleUpdateState on " + tileClass.getName());
        } catch (Throwable t) {
            mHookedTileClasses.remove(tileClass);
            log(Log.ERROR, TAG, "Failed to hook handleUpdateState on " + tileClass.getName(), t);
        }
    }

    private void applyScreenshotState(Object state, Context context) {
        if (state == null || context == null) {
            return;
        }
        Resources resources = context.getResources();
        int labelRes = resolveRes(resources, "quick_settings_screen_capture_label",
                "string", FALLBACK_LABEL_RES, true);
        int iconRes = resolveRes(resources, "ic_global_actions_screenshot",
                "drawable", FALLBACK_ICON_RES, false);
        CharSequence label;
        try {
            label = resources.getString(labelRes);
        } catch (Throwable t) {
            label = "Screenshot";
        }

        // QSTile.State fields. Keep the tile single-purpose: no secondary label, no long click
        // settings page and no expanded view.
        setField(state, "spec", TILE_SPEC);
        setField(state, "label", label);
        setField(state, "contentDescription", label);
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
            Object icon = mMaybeLoadResourceIcon.invoke(null, iconRes, context);
            if (icon != null) {
                setField(state, "icon", icon);
            }
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Failed to load screenshot tile icon", t);
        }
    }

    private void hookTileClicks() throws Throwable {
        for (String name : new String[]{"click", "longClick", "secondaryClick"}) {
            Method method = findOneArgMethod(mTileImplClass, name);
            if (method == null) {
                log(Log.WARN, TAG, "QSTileImpl." + name + " not found");
                continue;
            }
            final boolean isPrimaryClick = "click".equals(name);
            hook(method).intercept(chain -> {
                Object tile = chain.getThisObject();
                if (isScreenshotTile(tile)) {
                    if (isPrimaryClick) {
                        Context context = null;
                        try {
                            context = (Context) getField(tile, "mContext");
                        } catch (Throwable t) {
                            log(Log.ERROR, TAG, "Failed to read QSTileImpl.mContext", t);
                        }
                        performScreenshotAction(context);
                    }
                    return null;
                }
                return chain.proceed();
            });
        }
    }

    private boolean isScreenshotTile(Object tile) {
        if (tile == null || mTileSpecField == null) {
            return false;
        }
        try {
            return TILE_SPEC.equals(mTileSpecField.get(tile));
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Ensures our tile is present at the start of the first Quick Settings page in every non-empty
     * tile list parsed from Settings.Secure.QS_TILES. Empty settings are left untouched so the
     * system's "use default tiles" fallback still works.
     */
    private void hookTilesSettingConverter() throws Throwable {
        Class<?> converter = loadClass(
                "com.android.systemui.qs.pipeline.data.repository.TilesSettingConverter");
        Method toTilesList = converter.getDeclaredMethod("toTilesList", String.class);
        Method toTilesSet = converter.getDeclaredMethod("toTilesSet", String.class);

        hook(toTilesList).intercept(chain -> {
            Object result = chain.proceed();
            if (result instanceof List && !((List<?>) result).isEmpty()) {
                @SuppressWarnings("unchecked")
                List<Object> list = (List<Object>) result;
                return ensureScreenshotInList(list);
            }
            return result;
        });

        hook(toTilesSet).intercept(chain -> {
            Object result = chain.proceed();
            if (result instanceof Set && !((Set<?>) result).isEmpty()) {
                Set<?> original = (Set<?>) result;
                boolean present = false;
                for (Object item : original) {
                    if (TILE_SPEC.equals(specOf(item))) {
                        present = true;
                        break;
                    }
                }
                if (!present) {
                    Set<Object> copy = new LinkedHashSet<>(original);
                    Object spec = createTileSpec();
                    if (spec != null) {
                        copy.add(spec);
                    }
                    return copy;
                }
            }
            return result;
        });
    }

    private List<Object> ensureScreenshotInList(List<Object> original) {
        int existing = -1;
        for (int i = 0; i < original.size(); i++) {
            if (TILE_SPEC.equals(specOf(original.get(i)))) {
                existing = i;
                break;
            }
        }
        // Keep the tile where the user placed it as long as it is on the first page.
        if (existing == 0 || existing == 1) {
            return original;
        }
        Object spec = existing >= 0 ? original.get(existing) : createTileSpec();
        if (spec == null) {
            return original;
        }
        ArrayList<Object> copy = new ArrayList<>(original.size() + 1);
        for (Object item : original) {
            if (!TILE_SPEC.equals(specOf(item))) {
                copy.add(item);
            }
        }
        // Position 1 keeps the first tile (usually the large Internet tile) untouched while making
        // the screenshot button visible on the first Quick Settings page.
        copy.add(Math.min(1, copy.size()), spec);
        return copy;
    }

    /**
     * Adds the tile to the stock tile list so it shows up in the Quick Settings edit UI.
     */
    private void hookStockTilesRepository() throws Throwable {
        Class<?> repoClass = loadClass(
                "com.android.systemui.qs.panels.data.repository.StockTilesRepository");
        Constructor<?> constructor = repoClass.getDeclaredConstructor(Resources.class);
        Field stockTilesField = findField(repoClass, "stockTiles");
        if (stockTilesField == null) {
            throw new NoSuchFieldException("StockTilesRepository.stockTiles");
        }
        hook(constructor).intercept(chain -> {
            Object resources = chain.getArg(0);
            Object result = chain.proceed();
            if (resources instanceof Resources) {
                mSystemUiResources = (Resources) resources;
            }
            try {
                Object repository = chain.getThisObject();
                if (repository != null) {
                    Object value = stockTilesField.get(repository);
                    if (value instanceof List) {
                        @SuppressWarnings("unchecked")
                        List<Object> stockTiles = (List<Object>) value;
                        boolean present = false;
                        for (Object item : stockTiles) {
                            if (TILE_SPEC.equals(specOf(item))) {
                                present = true;
                                break;
                            }
                        }
                        if (!present) {
                            Object spec = createTileSpec();
                            if (spec != null) {
                                stockTiles.add(spec);
                            }
                        }
                    }
                }
            } catch (Throwable t) {
                log(Log.ERROR, TAG, "Failed to extend StockTilesRepository", t);
            }
            return result;
        });
    }

    /**
     * Supplies icon and label for the edit UI (icon, label, category) of the screenshot tile.
     */
    private void hookTileConfigProvider() throws Throwable {
        Class<?> providerClass = loadClass(
                "com.android.systemui.qs.tiles.base.shared.model.QSTileConfigProviderImpl");
        Class<?> eventLoggerClass = loadClass("com.android.systemui.qs.QsEventLoggerImpl");
        Constructor<?> constructor =
                providerClass.getDeclaredConstructor(Map.class, eventLoggerClass);
        hook(constructor).intercept(chain -> {
            Object originalMap = chain.getArg(0);
            Object eventLogger = chain.getArg(1);
            Object config = getOrCreateTileConfig();
            if (originalMap instanceof Map && config != null) {
                Map<Object, Object> updated = new LinkedHashMap<>();
                updated.putAll((Map<?, ?>) originalMap);
                updated.put(TILE_SPEC, config);
                Object result = chain.proceed(new Object[]{updated, eventLogger});
                log(Log.INFO, TAG, "Injected screenshot config into QSTileConfigProviderImpl");
                return result;
            }
            return chain.proceed();
        });

        Method hasConfig = findMethod(providerClass, "hasConfig", String.class);
        Method getConfig = findMethod(providerClass, "getConfig", String.class);
        if (hasConfig == null || getConfig == null) {
            throw new NoSuchMethodException("QSTileConfigProviderImpl.hasConfig/getConfig");
        }

        hook(hasConfig).intercept(chain -> {
            if (TILE_SPEC.equals(chain.getArg(0))) {
                return Boolean.TRUE;
            }
            return chain.proceed();
        });

        hook(getConfig).intercept(chain -> {
            if (TILE_SPEC.equals(chain.getArg(0))) {
                Object config = getOrCreateTileConfig();
                if (config != null) {
                    return config;
                }
            }
            return chain.proceed();
        });
    }

    private Object getOrCreateTileConfig() {
        Object config = mTileConfig;
        if (config != null) {
            return config;
        }
        synchronized (this) {
            config = mTileConfig;
            if (config != null) {
                return config;
            }
            try {
                Resources resources = mSystemUiResources;
                int iconRes = resolveRes(resources, "ic_global_actions_screenshot",
                        "drawable", FALLBACK_ICON_RES, false);
                int labelRes = resolveRes(resources, "quick_settings_screen_capture_label",
                        "string", FALLBACK_LABEL_RES, true);

                Class<?> uiConfigClass = loadClass(
                        "com.android.systemui.qs.tiles.base.shared.model.QSTileUIConfig$Resource");
                Constructor<?> uiConfigCtor = uiConfigClass.getDeclaredConstructor(int.class, int.class);
                Object uiConfig = uiConfigCtor.newInstance(iconRes, labelRes);

                Class<?> instanceIdClass = loadClass("com.android.internal.logging.InstanceId");
                Method fakeInstanceId = findMethod(instanceIdClass, "fakeInstanceId", int.class);
                Object instanceId = fakeInstanceId == null ? null : fakeInstanceId.invoke(null, -1);

                Class<?> configClass = loadClass(
                        "com.android.systemui.qs.tiles.base.shared.model.QSTileConfig");
                Class<?> uiConfigBase = loadClass(
                        "com.android.systemui.qs.tiles.base.shared.model.QSTileUIConfig");
                Class<?> policyClass = loadClass(
                        "com.android.systemui.qs.tiles.base.shared.model.QSTilePolicy");
                Constructor<?> configCtor = configClass.getDeclaredConstructor(
                        mTileSpecClass, uiConfigBase, instanceIdClass,
                        loadClass("com.android.systemui.qs.shared.model.TileCategory"),
                        String.class, policyClass, int.class);
                // 0x70 -> Kotlin defaults: metricsSpec = spec, policy = NoRestrictions,
                // autoRemoveOnUnavailable = true.
                config = configCtor.newInstance(
                        createTileSpec(), uiConfig, instanceId, getProvidedBySystemAppCategory(),
                        null, null, 0x70);
                mTileConfig = config;
                log(Log.INFO, TAG, "Created QSTileConfig for screenshot tile");
            } catch (Throwable t) {
                log(Log.ERROR, TAG, "Failed to create QSTileConfig", t);
            }
            return config;
        }
    }

    private Object getProvidedBySystemAppCategory() throws Throwable {
        Class<?> categoryClass = loadClass(
                "com.android.systemui.qs.shared.model.TileCategory");
        return categoryClass.getField("PROVIDED_BY_SYSTEM_APP").get(null);
    }

    /**
     * Customizes the edit UI entry for the screenshot tile. {@code EditTilesListInteractor}
     * normally reads icon, label and category from {@code QSTileConfig}; this constructor hook is
     * the reliable safety net in case those provider lookups were inlined or the provider instance
     * predates our hooks.
     */
    private void hookEditTileData() throws Throwable {
        Class<?> editTileDataClass = loadClass(
                "com.android.systemui.qs.panels.shared.model.EditTileData");
        Class<?> iconClass = loadClass("com.android.systemui.common.shared.model.Icon");
        Class<?> textClass = loadClass("com.android.systemui.common.shared.model.Text");
        Class<?> textLoadedClass = loadClass(
                "com.android.systemui.common.shared.model.Text$Loaded");
        Class<?> iconLoadedClass = loadClass(
                "com.android.systemui.common.shared.model.Icon$Loaded");
        Class<?> categoryClass = loadClass("com.android.systemui.qs.shared.model.TileCategory");
        Constructor<?> constructor = editTileDataClass.getDeclaredConstructor(
                mTileSpecClass, iconClass, textClass, textLoadedClass, iconLoadedClass,
                categoryClass);
        hook(constructor).intercept(chain -> {
            Object tileSpec = chain.getArg(0);
            if (!TILE_SPEC.equals(specOf(tileSpec))) {
                return chain.proceed();
            }
            try {
                Resources resources = mSystemUiResources;
                int iconRes = resolveRes(resources, "ic_global_actions_screenshot",
                        "drawable", FALLBACK_ICON_RES, false);
                int labelRes = resolveRes(resources, "quick_settings_screen_capture_label",
                        "string", FALLBACK_LABEL_RES, true);
                Object icon = createResourceIcon(iconRes, labelRes);
                Object label = createResourceText(labelRes);
                Object result = chain.proceed(new Object[]{
                        tileSpec, icon, label, null, null, getProvidedBySystemAppCategory()});
                log(Log.INFO, TAG, "Customized EditTileData for screenshot tile (icon="
                        + iconRes + ", label=" + labelRes + ")");
                return result;
            } catch (Throwable t) {
                log(Log.ERROR, TAG, "Failed to customize EditTileData", t);
                return chain.proceed();
            }
        });
    }

    private Object createResourceIcon(int iconRes, int labelRes) throws Throwable {
        Class<?> contentDescriptionClass = loadClass(
                "com.android.systemui.common.shared.model.ContentDescription");
        Class<?> contentDescriptionResourceClass = loadClass(
                "com.android.systemui.common.shared.model.ContentDescription$Resource");
        Constructor<?> contentDescriptionCtor =
                contentDescriptionResourceClass.getDeclaredConstructor(int.class);
        Object contentDescription = contentDescriptionCtor.newInstance(labelRes);

        Class<?> iconResourceClass = loadClass(
                "com.android.systemui.common.shared.model.Icon$Resource");
        Constructor<?> iconCtor =
                iconResourceClass.getDeclaredConstructor(int.class, contentDescriptionClass);
        return iconCtor.newInstance(iconRes, contentDescription);
    }

    private Object createResourceText(int labelRes) throws Throwable {
        Class<?> textResourceClass = loadClass(
                "com.android.systemui.common.shared.model.Text$Resource");
        Constructor<?> textCtor = textResourceClass.getDeclaredConstructor(int.class);
        return textCtor.newInstance(labelRes);
    }

    /**
     * Reads the PanelInteractor from a donor tile (ScreenRecordTile has one) and grabs its
     * ShadeController so the tile can collapse the shade before taking the screenshot.
     */
    private void captureShadeControllerFromTile(Object tile) {
        if (mShadeController != null || tile == null) {
            return;
        }
        try {
            Field panelField = findField(tile.getClass(), "mPanelInteractor");
            if (panelField == null) {
                return;
            }
            Object panelInteractor = panelField.get(tile);
            if (panelInteractor == null) {
                return;
            }
            Field shadeField = findField(panelInteractor.getClass(), "shadeController");
            if (shadeField == null) {
                return;
            }
            Object shadeController = shadeField.get(panelInteractor);
            if (shadeController != null) {
                mShadeController = shadeController;
                log(Log.INFO, TAG, "Captured ShadeController from donor tile ("
                        + shadeController.getClass().getName() + ")");
            }
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Unable to capture ShadeController from donor tile", t);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Screenshot action
    // ---------------------------------------------------------------------------------------------

    private void performScreenshotAction(Context context) {
        if (context == null) {
            log(Log.ERROR, TAG, "Screenshot tile has no context");
            return;
        }
        Context appContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        Handler handler = mMainHandler != null ? mMainHandler : new Handler(Looper.getMainLooper());
        AtomicBoolean triggered = new AtomicBoolean(false);
        Runnable capture = () -> {
            if (triggered.compareAndSet(false, true)) {
                takeScreenshot(appContext, handler);
            }
        };

        Object shadeController = mShadeController;
        if (shadeController != null) {
            ArrayList<Runnable> postCollapseActions = null;
            try {
                Field field = findField(shadeController.getClass(), "postCollapseActions");
                if (field != null) {
                    Object value = field.get(shadeController);
                    if (value instanceof ArrayList) {
                        @SuppressWarnings("unchecked")
                        ArrayList<Runnable> list = (ArrayList<Runnable>) value;
                        postCollapseActions = list;
                    }
                }
            } catch (Throwable t) {
                log(Log.WARN, TAG, "Unable to read postCollapseActions", t);
            }

            if (postCollapseActions != null) {
                final ArrayList<Runnable> actions = postCollapseActions;
                final Runnable scheduledCapture = () -> handler.post(capture);
                final Runnable fallback = () -> {
                    if (triggered.compareAndSet(false, true)) {
                        synchronized (actions) {
                            actions.remove(scheduledCapture);
                        }
                        takeScreenshot(appContext, handler);
                    }
                };
                synchronized (actions) {
                    actions.add(scheduledCapture);
                }
                try {
                    Method collapse = findMethod(shadeController.getClass(), "postAnimateCollapseShade");
                    if (collapse != null) {
                        collapse.invoke(shadeController);
                        // Safety net: if the collapse never reaches onClosingFinished, capture
                        // anyway once the animation window has passed.
                        handler.postDelayed(fallback, POST_COLLAPSE_TIMEOUT_MS);
                        log(Log.INFO, TAG, "Collapsing shade, screenshot queued");
                        return;
                    }
                } catch (Throwable t) {
                    log(Log.WARN, TAG, "postAnimateCollapseShade failed", t);
                }
                synchronized (actions) {
                    actions.remove(scheduledCapture);
                }
            }
        }

        // Fallback: collapse through StatusBarManager and capture after the animation.
        try {
            Object statusBarManager = appContext.getSystemService(Context.STATUS_BAR_SERVICE);
            if (statusBarManager != null) {
                Method collapse = findMethod(statusBarManager.getClass(), "collapsePanels");
                if (collapse != null) {
                    collapse.invoke(statusBarManager);
                }
            }
        } catch (Throwable t) {
            log(Log.WARN, TAG, "collapsePanels failed", t);
        }
        handler.postDelayed(capture, FALLBACK_SCREENSHOT_DELAY_MS);
        log(Log.INFO, TAG, "Screenshot queued with delayed fallback");
    }

    private void takeScreenshot(Context context, Handler handler) {
        try {
            Class<?> helperClass = loadClass("com.android.internal.util.ScreenshotHelper");
            Object helper = mScreenshotHelper;
            if (helper == null) {
                Constructor<?> constructor = helperClass.getDeclaredConstructor(Context.class);
                constructor.setAccessible(true);
                helper = constructor.newInstance(context);
                mScreenshotHelper = helper;
            }
            Method takeScreenshot = findMethod(helperClass, "takeScreenshot",
                    int.class, int.class, Handler.class, Consumer.class);
            if (takeScreenshot == null) {
                throw new NoSuchMethodException("ScreenshotHelper.takeScreenshot");
            }
            // type = 1 (FULLSCREEN), source = 7 (SCREEN_CAPTURE_UI)
            takeScreenshot.invoke(helper, 1, 7, handler, null);
            log(Log.INFO, TAG, "Screenshot requested");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Failed to request screenshot", t);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Resources and reflection helpers
    // ---------------------------------------------------------------------------------------------

    private int resolveRes(Resources resources, String name, String type,
                           int fallback, boolean cache) {
        int res = type.equals("string") ? mLabelRes : mIconRes;
        if (res != 0) {
            return res;
        }
        if (resources != null) {
            res = resources.getIdentifier(name, type, SYSTEMUI_PACKAGE);
        }
        if (res == 0) {
            res = fallback;
            if (resources == null || !cache) {
                return res;
            }
        }
        if (cache) {
            if (type.equals("string")) {
                mLabelRes = res;
            } else {
                mIconRes = res;
            }
        }
        return res;
    }

    private Object createTileSpec() {
        if (mTileSpecCreate == null) {
            log(Log.WARN, TAG, "TileSpec.create not available");
            return null;
        }
        try {
            return mTileSpecCreate.invoke(mTileSpecCompanion, TILE_SPEC);
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "TileSpec.create failed", t);
            return null;
        }
    }

    private String specOf(Object tileSpec) {
        if (tileSpec == null || mTileSpecGetSpec == null) {
            return null;
        }
        try {
            Object value = mTileSpecGetSpec.invoke(tileSpec);
            if (value instanceof String) {
                return (String) value;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private Class<?> loadClass(String name) throws ClassNotFoundException {
        return Class.forName(name, false, mClassLoader);
    }

    private static Object getField(Object target, String name) throws IllegalAccessException {
        Field field = findField(target.getClass(), name);
        if (field == null) {
            throw new NoSuchFieldError(target.getClass().getName() + "." + name);
        }
        return field.get(target);
    }

    private static void setField(Object target, String name, Object value) {
        Field field = findField(target.getClass(), name);
        if (field == null) {
            return;
        }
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

    private static Method findMethod(Class<?> type, String name, Class<?>... parameterTypes) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Method method = c.getDeclaredMethod(name, parameterTypes);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException ignored) {
            }
        }
        for (Class<?> iface : type.getInterfaces()) {
            try {
                Method method = iface.getMethod(name, parameterTypes);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private static Method findOneArgMethod(Class<?> type, String name) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            for (Method method : c.getDeclaredMethods()) {
                if (method.getName().equals(name) && method.getParameterCount() == 1) {
                    method.setAccessible(true);
                    return method;
                }
            }
        }
        return null;
    }

    private static Method findTwoArgMethod(Class<?> type, String name) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            for (Method method : c.getDeclaredMethods()) {
                if (method.getName().equals(name) && method.getParameterCount() == 2) {
                    method.setAccessible(true);
                    return method;
                }
            }
        }
        return null;
    }
}
