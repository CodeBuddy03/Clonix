package dev.cloneforge.runtime;

import android.content.pm.ApplicationInfo;
import android.os.Bundle;
import android.util.Log;
import android.webkit.WebView;

import java.io.File;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import dev.cloneforge.runtime.engine.ApkAssets;
import dev.cloneforge.runtime.engine.CertStore;
import dev.cloneforge.runtime.engine.CfConfig;
import dev.cloneforge.runtime.hooks.DeviceIdentityHook;
import dev.cloneforge.runtime.hooks.IntentRouterHook;
import dev.cloneforge.runtime.hooks.PackageNameRouter;
import dev.cloneforge.runtime.hooks.ProviderUriHook;
import dev.cloneforge.runtime.hooks.SignatureSpoofHook;
import dev.cloneforge.runtime.hooks.SmsOtpFallbackHook;

/**
 * The CloneForge in-process runtime engine ("the brain").
 *
 * Init sequence (called from {@link CFComponentFactory#instantiateClassLoader} or, as a
 * fallback for non-factory launches, from {@link CFBootstrapApplication}):
 * <ol>
 *   <li>Parse manifest meta-data + assets/cloneforge/config.json (Context-free, straight
 *       from the clone's own APK via ZipFile).</li>
 *   <li>Extract the byte-exact ORIGINAL base APK (assets/cloneforge/origin_apk.bin) to
 *       {@code files/.cf_origin_base.apk} with 0400-style permissions.</li>
 *   <li>Isolate multi-process WebView data ({@code WebView.setDataDirectorySuffix}).</li>
 *   <li>Load libcloneforge_core.so and call {@link #nativeInitHooks} (ShadowHook
 *       openat/faccessat/fstatat64 redirection + /proc/self/maps filtering).</li>
 *   <li>Install Java hooks: SignatureSpoofHook + IntentRouterHook (pure reflection, always),
 *       then PackageNameRouter / ProviderUriHook / DeviceIdentityHook (LSPlant-gated,
 *       translation-table + persisted-identity fallback).</li>
 * </ol>
 *
 * Every hook installation is wrapped in its own try/catch: the engine NEVER throws an
 * uncaught exception and the clone never dies because of us.
 */
public final class CloneRuntimeEngine {

    public static final String TAG = "CloneForgeRuntime";

    // ---------------------------------------------------------------------------------------------
    // LSPlant availability
    // ---------------------------------------------------------------------------------------------
    /**
     * LSPlant Java-side integration flag.
     *
     * Set to {@code true} ONLY after a successful {@link dev.cloneforge.runtime.hooks.LsplantNative}-bridge init
     * ({@code lsplant::Init} via the C++ side in native-bridge/src/main/cpp/lsplant_bridge.cpp).
     * Mirrored v6.4 C++ API: lsplant::Init(JNIEnv*, const InitInfo&{inline_hooker,
     * inline_unhooker, art_symbol_resolver, generated_class_name="LSPHooker_", ...}),
     * lsplant::Hook(JNIEnv*, target, hookerObject, callbackMethod) -> backup Method,
     * lsplant::UnHook / lsplant::Deoptimize.
     *
     * Flipped inside {@link #ensureNativeLoaded()} right after {@link #nativeInitHooks} so the
     * ShadowHook openat/faccessat/fstatat64 hooks are live BEFORE LSPlant inline-hooks ART
     * internals (required ordering: loadLibrary -> nativeInitHooks -> LSPlant init -> LSPlant
     * hooks). On any failure the flag stays false and PackageNameRouter / ProviderUriHook /
     * DeviceIdentityHook degrade to their reflection/table fallbacks as documented.
     */
    public static volatile boolean HAS_LSPLANT = false;

    private static final String ASSET_DIR_SUFFIX = "/files";
    private static final String ORIGIN_APK_FILENAME = ".cf_origin_base.apk";

    // ---------------------------------------------------------------------------------------------
    // Config state (singletons; process-wide, immutable after loading)
    // ---------------------------------------------------------------------------------------------
    private static final AtomicBoolean sConfigLoaded = new AtomicBoolean(false);
    private static final AtomicBoolean sNativeInitialized = new AtomicBoolean(false);

    private static volatile CfConfig sConfig = new CfConfig();
    private static volatile String sOrigApplicationClass = null;
    private static volatile String sOrigFactoryClass = null;
    private static volatile String sApkPath = null;     // clone's installed base.apk path
    private static volatile String sFilesDir = null;    // /data/user/0/<clone_pkg>/files
    private static volatile String sOriginApkPath = null; // extracted clean original APK
    private static volatile byte[] sOriginCertDer = null;

    // ---------------------------------------------------------------------------------------------
    // Native bridge. System.loadLibrary("cloneforge_core") happens in ensureNativeLoaded().
    // ---------------------------------------------------------------------------------------------
    private static native void nativeInitHooks(String origPkg, String clonePkg,
                                               String cleanOriginApkPath, String installedBaseApkPath);

    /** Points native file redirection at the clone's synthetic kernel boot ID file. */
    private static native void nativeSetBootIdPath(String path);

    private CloneRuntimeEngine() {
    }

    // ---------------------------------------------------------------------------------------------
    // Entry points
    // ---------------------------------------------------------------------------------------------

    /**
     * Stage 1: parse meta-data + assets from the clone's ApplicationInfo. Context-free, safe
     * to call from AppComponentFactory.instantiateClassLoader. Idempotent.
     */
    public static void preloadFromApplicationInfo(ApplicationInfo aInfo) {
        if (aInfo == null || !sConfigLoaded.compareAndSet(false, true)) {
            return;
        }
        try {
            readMetaData(aInfo);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to read manifest meta-data", t);
        }
        try {
            sApkPath = (aInfo.sourceDir != null && !aInfo.sourceDir.isEmpty()) ? aInfo.sourceDir : null;
        } catch (Throwable t) {
            Log.e(TAG, "ApplicationInfo.sourceDir unavailable", t);
        }
        try {
            resolveFilesDir(aInfo);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to resolve files dir", t);
        }
        try {
            loadConfigFromAssets();
        } catch (Throwable t) {
            Log.e(TAG, "Failed to load assets/cloneforge/config.json", t);
        }
        try {
            sOriginCertDer = ApkAssets.readAsset(sApkPath, ApkAssets.ASSET_ORIG_CERT);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to read origin_cert.der", t);
        }
        if (sConfig.clonePkg != null && !sConfig.clonePkg.isEmpty()
                && sConfig.origPkg != null && !sConfig.origPkg.isEmpty()) {
            Log.i(TAG, "CloneForge config loaded: " + sConfig.origPkg + " -> " + sConfig.clonePkg
                    + " (suffix=" + sConfig.cloneSuffix + ", engine=" + sConfig.engineVersion + ")");
        }
    }

    /**
     * Stage 2: full runtime initialization. Idempotent (guard CAS), never throws.
     * Called once per process at the earliest lifecycle moment.
     */
    public static void ensureRuntimeInitialized(ClassLoader cl) {
        if (!sConfigLoaded.get()) {
            // Without config we cannot meaningfully hook; Log a hint for integrators.
            Log.w(TAG, "ensureRuntimeInitialized called before preloadFromApplicationInfo");
            return;
        }
        if (!sNativeInitialized.compareAndSet(false, true)) {
            return; // already initialized
        }

        installHooks(cl);
        Log.i(TAG, "CloneForge runtime engine ready (hasLsplant=" + HAS_LSPLANT + ")");
    }

    /**
     * Spec-compat alias used by the reference §4.2 implementation.
     */
    public static void installEarlyBinderHooks(ClassLoader cl) {
        ensureRuntimeInitialized(cl);
    }

    // ---------------------------------------------------------------------------------------------
    // Accessors used across the payload
    // ---------------------------------------------------------------------------------------------
    public static String getOriginalApplicationClassName() {
        return sOrigApplicationClass;
    }

    public static String getOriginalFactoryClassName() {
        return sOrigFactoryClass;
    }

    public static String getOriginalPackage() {
        return sConfig.origPkg;
    }

    public static String getClonePackage() {
        return sConfig.clonePkg;
    }

    public static String getCloneSuffix() {
        return sConfig.cloneSuffix;
    }

    /** True when the clone carries RECEIVE_SMS for the SMS Retriever OTP fallback. */
    public static boolean isSmsRetrieverFallback() {
        return sConfig.smsRetrieverFallback;
    }

    public static String getEngineVersion() {
        return sConfig.engineVersion;
    }

    public static Map<String, String> getAuthorityMap() {
        return Collections.unmodifiableMap(sConfig.authorityMap);
    }

    public static Map<String, String> getPermissionMap() {
        return Collections.unmodifiableMap(sConfig.permissionMap);
    }

    public static Map<String, String> getAccountTypeMap() {
        return Collections.unmodifiableMap(sConfig.accountTypeMap);
    }

    public static String getApkPath() {
        return sApkPath;
    }

    public static String getFilesDir() {
        return sFilesDir;
    }

    public static byte[] getOriginCertDer() {
        return sOriginCertDer;
    }

    public static boolean isReady() {
        return sNativeInitialized.get();
    }

    // ---------------------------------------------------------------------------------------------
    // Internals
    // ---------------------------------------------------------------------------------------------

    /** Reads cf.* manifest meta-data keys from the clone ApplicationInfo bundle. */
    private static void readMetaData(ApplicationInfo aInfo) {
        Bundle md = aInfo.metaData;
        if (md == null) {
            // Notes: some launch paths deliver ApplicationInfo without the GET_META_DATA bundle;
            // config.json still carries the authoritative data below.
            Log.w(TAG, "ApplicationInfo.metaData is null; falling back to config.json only");
            return;
        }
        if (sOrigApplicationClass == null || sOrigApplicationClass.isEmpty()) {
            sOrigApplicationClass = md.getString("cf.orig_application");
        }
        if (sOrigFactoryClass == null || sOrigFactoryClass.isEmpty()) {
            sOrigFactoryClass = md.getString("cf.orig_factory");
        }
        String mdOrigPkg = md.getString("cf.orig_package");
        String mdClonePkg = md.getString("cf.clone_package");
        String mdCloneSuffix = md.getString("cf.clone_suffix");
        // Meta-data wins only when config.json has not filled them yet (it is more current).
        CfConfig cfg = sConfig;
        if (cfg.origPkg == null || cfg.origPkg.isEmpty()) {
            cfg.origPkg = mdOrigPkg != null ? mdOrigPkg : "";
        }
        if (cfg.clonePkg == null || cfg.clonePkg.isEmpty()) {
            cfg.clonePkg = mdClonePkg != null ? mdClonePkg : "";
        }
        if (cfg.cloneSuffix == null || cfg.cloneSuffix.isEmpty()) {
            cfg.cloneSuffix = mdCloneSuffix != null ? mdCloneSuffix : "";
        }
        sConfig = cfg;
    }

    /** Resolves the private files dir from aInfo.dataDir with a /data/user/0/<clone>/files fallback. */
    private static void resolveFilesDir(ApplicationInfo aInfo) {
        if (sFilesDir != null && !sFilesDir.isEmpty()) {
            return;
        }
        String dataDir = aInfo.dataDir;
        String base;
        if (dataDir != null && !dataDir.isEmpty()) {
            base = dataDir.endsWith(ASSET_DIR_SUFFIX) ? dataDir : dataDir + ASSET_DIR_SUFFIX;
        } else if (sConfig.clonePkg != null && !sConfig.clonePkg.isEmpty()) {
            // Conservative fallback for cold factory paths (primary user only).
            base = "/data/user/0/" + sConfig.clonePkg + ASSET_DIR_SUFFIX;
        } else {
            base = null;
        }
        if (base != null) {
            File dir = new File(base);
            try {
                if (!dir.exists()) {
                    dir.mkdirs();
                }
            } catch (Throwable ignored) {
            }
            sFilesDir = base;
        }
    }

    /** Parses assets/cloneforge/config.json straight out of the clone APK. */
    private static void loadConfigFromAssets() {
        byte[] json = ApkAssets.readAsset(sApkPath, ApkAssets.ASSET_CONFIG);
        if (json == null || json.length == 0) {
            Log.w(TAG, "config.json missing from clone APK; relying on meta-data only");
            return;
        }
        CfConfig parsed = CfConfig.parse(new java.io.ByteArrayInputStream(json));
        if (parsed.origPkg != null && !parsed.origPkg.isEmpty()) {
            CfConfig merged = new CfConfig();
            merged.engineVersion = parsed.engineVersion;
            merged.origPkg = parsed.origPkg;
            merged.clonePkg = parsed.clonePkg;
            merged.cloneSuffix = parsed.cloneSuffix;
            merged.origApplication = parsed.origApplication;
            merged.origFactory = parsed.origFactory;
            merged.authorityMap = new HashMap<>(parsed.authorityMap);
            merged.permissionMap = new HashMap<>(parsed.permissionMap);
            merged.accountTypeMap = new HashMap<>(parsed.accountTypeMap);
            merged.identityMap = new HashMap<>(parsed.identityMap);
            merged.androidIdOverride = parsed.androidIdOverride;
            merged.smsRetrieverFallback = parsed.smsRetrieverFallback;
            merged.proxyHost = parsed.proxyHost;
            merged.proxyPort = parsed.proxyPort;
            merged.proxyUser = parsed.proxyUser;
            merged.proxyPassword = parsed.proxyPassword;

            if ((sOrigApplicationClass == null || sOrigApplicationClass.isEmpty())
                    && parsed.origApplication != null && !parsed.origApplication.isEmpty()) {
                sOrigApplicationClass = parsed.origApplication;
            }
            if ((sOrigFactoryClass == null || sOrigFactoryClass.isEmpty())
                    && parsed.origFactory != null && !parsed.origFactory.isEmpty()) {
                sOrigFactoryClass = parsed.origFactory;
            }

            sConfig = merged;
            Log.i(TAG, "Config loaded from assets: origPkg=" + merged.origPkg
                    + ", clonePkg=" + merged.clonePkg
                    + ", origApp=" + sOrigApplicationClass
                    + ", origFactory=" + sOrigFactoryClass);
        }
    }

    private static void installHooks(ClassLoader cl) {
        // 1. WebView multi-process data isolation (throws if two different suffixes were set
        //    by conflicting init paths — silently tolerated per spec §8 edge-case table).
        try {
            String suffix = "cf_" + (sConfig.cloneSuffix != null ? sConfig.cloneSuffix : "");
            WebView.setDataDirectorySuffix(suffix);
        } catch (IllegalStateException dup) {
            Log.i(TAG, "WebView data suffix already set; ignoring duplicate call");
        } catch (Throwable t) {
            Log.w(TAG, "WebView.setDataDirectorySuffix failed", t);
        }

        // 2. Extract the clean ORIGINAL base APK (byte-exact, 0400 owner-read) for native
        //    open()/fstatat64() redirection (spec §6.2 rule 1).
        sOriginApkPath = null;
        if (sFilesDir != null && sApkPath != null) {
            File dest = new File(sFilesDir, ORIGIN_APK_FILENAME);
            boolean ok = ApkAssets.extractAssetTo(sApkPath, ApkAssets.ASSET_ORIGIN_APK, dest,
                    ApkAssets.ReusePolicy.REUSE_IF_EXISTS);
            sOriginApkPath = ok ? dest.getAbsolutePath() : null;
        } else {
            Log.w(TAG, "filesDir/apkPath unavailable; native origin-APK redirection disabled "
                    + "(filesDir=" + sFilesDir + ", apkPath=" + sApkPath + ")");
        }

        // 3. Native bridge: ShadowHook openat/faccessat/fstatat64 + /proc/self/maps filtering.
        ensureNativeLoaded();

        // 3b. Clone proxy (optional, baked into config.json by CloniX Settings).
        applyProxy(sConfig);

        // 4. Signature & installer provenance spoofing (pure reflection dynamic proxy — always).
        try {
            new SignatureSpoofHook(sConfig.origPkg, sConfig.clonePkg,
                    CertStore.signatureFromDer(sOriginCertDer)).install();
            Log.i(TAG, "SignatureSpoofHook installed");
        } catch (Throwable t) {
            Log.e(TAG, "SignatureSpoofHook install failed (degraded)", t);
        }

        // 5. Intent/Binder routing (pure reflection proxies on IActivityManager /
        //    IActivityTaskManager — always; covers hard-coded ComponentName/setPackage rewrites
        //    AND the API 34+ RECEIVER_EXPORTED enforcement, spec §8).
        try {
            IntentRouterHook.install(sConfig.origPkg, sConfig.clonePkg);
            Log.i(TAG, "IntentRouterHook installed");
        } catch (Throwable t) {
            Log.e(TAG, "IntentRouterHook install failed (degraded)", t);
        }

        // 6. Stack-aware getPackageName() router (LSPlant-gated; table/Binder fallback otherwise).
        try {
            PackageNameRouter.install(sConfig.origPkg, sConfig.clonePkg);
        } catch (Throwable t) {
            Log.w(TAG, "PackageNameRouter install failed (degraded)", t);
        }

        // 7. ContentProvider/FileProvider authority translation table (always active) + LSPlant
        //    ContentResolver hooks (gated internally).
        try {
            ProviderUriHook.install(sConfig.origPkg, sConfig.cloneSuffix, sConfig.authorityMap);
            Log.i(TAG, "ProviderUriHook installed");
        } catch (Throwable t) {
            Log.e(TAG, "ProviderUriHook install failed (degraded)", t);
        }

        // 8. Per-clone synthetic device identity (persisted profile + cheap reflection hooks).
        try {
            Map<String, String> identity = new HashMap<>(sConfig.identityMap);
            if (sConfig.androidIdOverride != null && !sConfig.androidIdOverride.isEmpty()) {
                identity.put("android_id", sConfig.androidIdOverride);
            }
            DeviceIdentityHook.init(sFilesDir, sConfig.clonePkg, sConfig.origPkg, identity);
            Log.i(TAG, "DeviceIdentityHook installed");
        } catch (Throwable t) {
            Log.e(TAG, "DeviceIdentityHook install failed (degraded)", t);
        }

        // 8b. Native boot ID: /proc/sys/kernel/random/boot_id reads the clone's value.
        try {
            String bootId = DeviceIdentityHook.getBootId();
            if (bootId != null && !bootId.isEmpty() && sFilesDir != null) {
                File bootFile = new File(sFilesDir, ".cf_boot_id");
                java.io.FileOutputStream out = new java.io.FileOutputStream(bootFile, false);
                out.write((bootId + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                out.close();
                nativeSetBootIdPath(bootFile.getAbsolutePath());
                Log.i(TAG, "Native boot_id redirect active: " + bootId);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Native boot_id redirect unavailable", t);
        }

        // 9. AccountAuthenticator & SyncAdapter XML isolation (Spec §8).
        try {
            dev.cloneforge.runtime.hooks.AccountManagerHook.install(
                    sConfig.origPkg, sConfig.clonePkg, sConfig.cloneSuffix,
                    sConfig.accountTypeMap, sConfig.authorityMap);
            Log.i(TAG, "AccountManagerHook installed");
        } catch (Throwable t) {
            Log.e(TAG, "AccountManagerHook install failed (degraded)", t);
        }

        // 10. Per-clone SMS OTP fallback: forward incoming OTP SMS to the app's own
        //     SMS Retriever receiver (needed because clones have a different signature hash).
        if (sConfig.smsRetrieverFallback) {
            try {
                SmsOtpFallbackHook.schedule(sConfig.clonePkg);
                Log.i(TAG, "SMS OTP fallback scheduled for " + sConfig.clonePkg);
            } catch (Throwable t) {
                Log.w(TAG, "SMS OTP fallback scheduling failed", t);
            }
        }
    }

    /** Routes clone HTTP/HTTPS traffic through the configured proxy. Never throws. */
    private static void applyProxy(CfConfig cfg) {
        try {
            if (cfg == null || cfg.proxyHost == null || cfg.proxyHost.trim().isEmpty()
                    || cfg.proxyPort <= 0 || cfg.proxyPort > 65535) {
                return;
            }
            final String host = cfg.proxyHost.trim();
            final int port = cfg.proxyPort;
            System.setProperty("http.proxyHost", host);
            System.setProperty("http.proxyPort", String.valueOf(port));
            System.setProperty("https.proxyHost", host);
            System.setProperty("https.proxyPort", String.valueOf(port));
            System.setProperty("http.nonProxyHosts", "localhost|127.0.0.1|10.0.2.2");
            final java.net.Proxy proxy = new java.net.Proxy(java.net.Proxy.Type.HTTP,
                    new java.net.InetSocketAddress(host, port));
            final String user = cfg.proxyUser;
            final String pass = cfg.proxyPassword;
            if (user != null && !user.isEmpty()) {
                java.net.Authenticator.setDefault(new java.net.Authenticator() {
                    @Override
                    protected java.net.PasswordAuthentication getPasswordAuthentication() {
                        if (getRequestorType() == java.net.Authenticator.RequestorType.PROXY) {
                            return new java.net.PasswordAuthentication(user,
                                    pass == null ? new char[0] : pass.toCharArray());
                        }
                        return null;
                    }
                });
            }
            java.net.ProxySelector.setDefault(new java.net.ProxySelector() {
                @Override
                public java.util.List<java.net.Proxy> select(java.net.URI uri) {
                    if (uri == null || uri.getHost() == null) {
                        return java.util.Collections.singletonList(java.net.Proxy.NO_PROXY);
                    }
                    String h = uri.getHost();
                    if ("localhost".equals(h) || "127.0.0.1".equals(h) || "10.0.2.2".equals(h)) {
                        return java.util.Collections.singletonList(java.net.Proxy.NO_PROXY);
                    }
                    return java.util.Collections.singletonList(proxy);
                }

                @Override
                public void connectFailed(java.net.URI uri, java.net.SocketAddress sa,
                                          java.io.IOException ioe) {
                }
            });
            Log.i(TAG, "Clone proxy enabled: " + host + ":" + port);
        } catch (Throwable t) {
            Log.w(TAG, "Proxy setup failed (continuing without proxy)", t);
        }
    }

    /** Loads libcloneforge_core.so and invokes the native init, sweeping all failures. */
    private static void ensureNativeLoaded() {
        try {
            System.loadLibrary("cloneforge_core");
            String orig = sConfig.origPkg != null ? sConfig.origPkg : "";
            String clone = sConfig.clonePkg != null ? sConfig.clonePkg : "";
            String originApk = sOriginApkPath != null ? sOriginApkPath : "";
            String installedApk = sApkPath != null ? sApkPath : "";
            nativeInitHooks(orig, clone, originApk, installedApk);
            Log.i(TAG, "nativeInitHooks completed (origin=" + originApk + ")");
        } catch (UnsatisfiedLinkError nle) {
            // Payload may be detached from native-bridge (unit tests / future A/B).
            Log.e(TAG, "libcloneforge_core.so not found — native I/O redirection DISABLED", nle);
        } catch (Throwable t) {
            Log.e(TAG, "nativeInitHooks failed — native I/O redirection may be off", t);
        }

        // LSPlant init — MUST come after nativeInitHooks (ShadowHook inline hooker backing the
        // LSPlant InitInfo) and BEFORE any LSPlant hook installation. On success HAS_LSPLANT
        // flips true; otherwise the three gated subsystems degrade as documented.
        try {
            HAS_LSPLANT = dev.cloneforge.runtime.hooks.LsplantNative.initOnce();
        } catch (Throwable t) {
            Log.w(TAG, "LSPlant bridge init failed — ART-level hooks OFF (degraded)", t);
            HAS_LSPLANT = false;
        }
    }
}
