package dev.cloneforge.runtime.hooks;

import android.util.Base64;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Subsystem 5 — Per-Clone Hardware & Telemetry Identity Isolation (Spec §5.4).
 *
 * On first launch a VirtualDeviceProfile is generated for THIS clone (keyed off clone_pkg via
 * HMAC-SHA256 over a per-clone SecureRandom device seed) and persisted to
 * {@code files/.cf_identity.json} with 0600-style permissions. Values then survive process
 * restarts, guaranteeing that two clones of the same app cannot correlate the same device.
 *
 * The CloniX builder also generates the full identity at clone time (see config.json
 * "identity"); those values are applied here when present so the clone keeps exactly the
 * identifiers that CloniX showed for it.
 *
 * Profile fields:
 * <pre>
 *   android_id                : 16 lowercase hex chars (SSAID)
 *   advertising_id            : random v4 UUID (GAID / AAID)
 *   app_set_id                : random v4 UUID
 *   firebase_installation_id  : 22-char base64url string
 *   imei                      : Luhn-valid 15-digit, "35" TAC prefix
 *   meid                      : 14 hex chars, "A0" prefix
 *   serial_number             : "CF" + 10 hex chars
 *   wifi_mac / bluetooth_mac  : 02:XX:XX:XX:XX:XX (locally administered unicast)
 *   iccid                     : 19 digits, "89" telecom prefix
 *   imsi                      : MCC + MNC + 10 digits
 *   gsf_id                    : 16 lowercase hex chars
 *   oaid                      : random v4 UUID
 *   widevine_id               : Base64 of 32 deterministic pseudo-random bytes
 *   boot_id                   : random v4 UUID
 *   build_brand/model/manufacturer/fingerprint/bootloader/radio/sdk_int
 *   carrier_name, mcc, mnc, sim_country, network_country
 * </pre>
 *
 * ART-level spoofing uses method hooks (LSPlant) installed via
 * {@link dev.cloneforge.runtime.hooks.Hooker} when
 * {@link dev.cloneforge.runtime.CloneRuntimeEngine#HAS_LSPLANT} is true; without the bridge,
 * only the persisted profile ships (exposed via the static getters so engine/overlay code can
 * consume it).
 */
public final class DeviceIdentityHook {

    private static final String TAG = "CloneForgeRuntime";
    private static final String PROFILE_FILE = ".cf_identity.json";

    private static volatile VirtualDeviceProfile sProfile;
    private static volatile boolean sInitialized = false;

    private DeviceIdentityHook() {
    }

    // ---------------------------------------------------------------------------------------------
    // Init / persistence
    // ---------------------------------------------------------------------------------------------

    /** Bootstraps (or loads) the per-clone identity profile. Never throws. */
    public static void init(String filesDir, String clonePkg, String origPkg) {
        init(filesDir, clonePkg, origPkg, (Map<String, String>) null);
    }

    /**
     * Same as {@link #init(String, String, String)} but applies the identities generated at
     * clone time (config.json "identity") on top of the persisted profile. A null/empty map
     * keeps the generated per-clone values.
     */
    public static void init(String filesDir, String clonePkg, String origPkg,
                            Map<String, String> identityOverrides) {
        if (sInitialized) {
            return;
        }
        sInitialized = true;
        try {
            File f = new File(filesDir, PROFILE_FILE);
            VirtualDeviceProfile loaded = readProfile(f);
            if (loaded == null) {
                loaded = generateProfile(clonePkg);
                writeProfile(f, loaded);
                Log.i(TAG, "VirtualDeviceProfile generated for " + clonePkg + " -> " + f.getAbsolutePath());
            } else {
                Log.i(TAG, "VirtualDeviceProfile loaded for " + clonePkg);
            }
            if (identityOverrides != null && !identityOverrides.isEmpty()) {
                if (applyOverrides(loaded, identityOverrides)) {
                    writeProfile(f, loaded);
                    Log.i(TAG, "VirtualDeviceProfile updated from clone config for " + clonePkg);
                }
            }
            sProfile = loaded;
        } catch (Throwable t) {
            Log.e(TAG, "DeviceIdentityHook init failed; identity spoofing inactive", t);
        }

        installLsplantHooks();
    }

    /**
     * Logs the identifiers this clone really sees, plus the values of its own profile.
     *
     * Android builds the ANDROID_ID from the APK signing key, the user and the device. Each
     * clone is signed with its own key, so every clone already gets its own ANDROID_ID from
     * the system. This line makes that visible in logcat.
     */
    public static void reportIdentity(final android.content.Context ctx) {
        if (ctx == null) {
            return;
        }
        // The Application has no base context yet when the factory creates it, so the log
        // runs a moment later on the main thread.
        try {
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                    new Runnable() {
                        @Override
                        public void run() {
                            logIdentity(ctx);
                        }
                    }, 1500L);
        } catch (Throwable t) {
            Log.w(TAG, "Could not schedule the device identity log", t);
        }
    }

    private static void logIdentity(android.content.Context ctx) {
        if (ctx == null) {
            return;
        }
        String seenAndroidId;
        try {
            seenAndroidId = android.provider.Settings.Secure.getString(
                    ctx.getContentResolver(), android.provider.Settings.Secure.ANDROID_ID);
        } catch (Throwable t) {
            Log.w(TAG, "Could not read the system ANDROID_ID", t);
            return;
        }
        VirtualDeviceProfile p = sProfile;
        Log.i(TAG, "Device identity: android_id seen=" + seenAndroidId
                + " profile=" + (p == null ? null : p.androidId)
                + " package=" + ctx.getPackageName()
                + " build=" + android.os.Build.BRAND + "/" + android.os.Build.MODEL
                + " profile build=" + (p == null ? null : p.buildBrand + "/" + p.buildModel)
                + " profile gaid=" + (p == null ? null : p.advertisingId));
    }

    // ---------------------------------------------------------------------------------------------
    // Public accessors (usable by engine/overlay consumers even without LSPlant)
    // ---------------------------------------------------------------------------------------------
    public static String getAndroidId() {
        VirtualDeviceProfile p = sProfile;
        return p == null ? null : p.androidId;
    }

    public static byte[] getWidevineId() {
        VirtualDeviceProfile p = sProfile;
        if (p == null || p.widevineIdB64 == null) {
            return null;
        }
        try {
            return Base64.decode(p.widevineIdB64, Base64.NO_WRAP);
        } catch (Throwable t) {
            return null;
        }
    }

    public static String getAdvertisingId() {
        VirtualDeviceProfile p = sProfile;
        return p == null ? null : p.advertisingId;
    }

    public static String getAppSetId() {
        VirtualDeviceProfile p = sProfile;
        return p == null ? null : p.appSetId;
    }

    public static String getFirebaseInstallationId() {
        VirtualDeviceProfile p = sProfile;
        return p == null ? null : p.firebaseInstallationId;
    }

    public static String getImei() {
        VirtualDeviceProfile p = sProfile;
        return p == null ? null : p.imei;
    }

    public static String getMeid() {
        VirtualDeviceProfile p = sProfile;
        return p == null ? null : p.meid;
    }

    public static String getIccid() {
        VirtualDeviceProfile p = sProfile;
        return p == null ? null : p.iccid;
    }

    public static String getImsi() {
        VirtualDeviceProfile p = sProfile;
        return p == null ? null : p.imsi;
    }

    public static String getWifiMac() {
        VirtualDeviceProfile p = sProfile;
        return p == null ? null : p.wifiMac;
    }

    public static String getBluetoothMac() {
        VirtualDeviceProfile p = sProfile;
        return p == null ? null : p.bluetoothMac;
    }

    public static String getBluetoothName() {
        VirtualDeviceProfile p = sProfile;
        return p == null ? null : p.bluetoothName;
    }

    public static String getSerialNumber() {
        VirtualDeviceProfile p = sProfile;
        return p == null ? null : p.serialNumber;
    }

    public static String getGsfId() {
        VirtualDeviceProfile p = sProfile;
        return p == null ? null : p.gsfId;
    }

    public static String getOaid() {
        VirtualDeviceProfile p = sProfile;
        return p == null ? null : p.oaid;
    }

    public static String getBootId() {
        VirtualDeviceProfile p = sProfile;
        return p == null ? null : p.bootId;
    }

    public static String getCarrierName() {
        VirtualDeviceProfile p = sProfile;
        return p == null ? null : p.carrierName;
    }

    public static String getMcc() {
        VirtualDeviceProfile p = sProfile;
        return p == null ? null : p.mcc;
    }

    public static String getMnc() {
        VirtualDeviceProfile p = sProfile;
        return p == null ? null : p.mnc;
    }

    public static String getSimCountry() {
        VirtualDeviceProfile p = sProfile;
        return p == null ? null : p.simCountry;
    }

    public static String getNetworkCountry() {
        VirtualDeviceProfile p = sProfile;
        return p == null ? null : p.networkCountry;
    }

    public static String getBuildBrand() {
        VirtualDeviceProfile p = sProfile;
        return p == null ? null : p.buildBrand;
    }

    public static String getBuildModel() {
        VirtualDeviceProfile p = sProfile;
        return p == null ? null : p.buildModel;
    }

    public static String getBuildManufacturer() {
        VirtualDeviceProfile p = sProfile;
        return p == null ? null : p.buildManufacturer;
    }

    public static String getBuildFingerprint() {
        VirtualDeviceProfile p = sProfile;
        return p == null ? null : p.buildFingerprint;
    }

    public static String getBuildBootloader() {
        VirtualDeviceProfile p = sProfile;
        return p == null ? null : p.buildBootloader;
    }

    public static String getBuildRadio() {
        VirtualDeviceProfile p = sProfile;
        return p == null ? null : p.buildRadio;
    }

    public static String getSdkInt() {
        VirtualDeviceProfile p = sProfile;
        return p == null ? null : p.sdkInt;
    }

    // ---------------------------------------------------------------------------------------------
    // Profile generation (SecureRandom seed + HMAC-SHA256 seeded by clone_pkg)
    // ---------------------------------------------------------------------------------------------
    private static VirtualDeviceProfile generateProfile(String clonePkg) {
        VirtualDeviceProfile p = new VirtualDeviceProfile();
        byte[] seed = new byte[32];
        new SecureRandom().nextBytes(seed);
        String seedB64 = Base64.encodeToString(seed, Base64.NO_WRAP);
        String pkg = clonePkg == null ? "" : clonePkg;

        p.androidId = toHex(hmac(seed, pkg + ":android_id"), 16);
        p.widevineIdB64 = Base64.encodeToString(
                hmacChain(seed, pkg, "widevine", /*bytes=*/ 32), Base64.NO_WRAP);
        p.advertisingId = uuidFrom(hmac(seed, pkg + ":advertising_id")).toString();
        p.appSetId = uuidFrom(hmac(seed, pkg + ":app_set_id")).toString();
        p.firebaseInstallationId = base64Url(hmac(seed, pkg + ":fid"), 22);
        p.imei = buildImei(hmac(seed, pkg + ":imei"));
        p.meid = "A0" + toHex(hmac(seed, pkg + ":meid"), 12).toUpperCase(Locale.US);
        p.iccid = buildIccid(hmac(seed, pkg + ":iccid"));
        p.wifiMac = buildMac(hmac(seed, pkg + ":wifi_mac"));
        p.bluetoothMac = buildMac(hmac(seed, pkg + ":bt_mac"));
        p.bluetoothName = "CF-" + toHex(hmac(seed, pkg + ":bt_name"), 6).toUpperCase(Locale.US);
        p.serialNumber = "CF" + toHex(hmac(seed, pkg + ":serial"), 10).toUpperCase(Locale.US);

        int carrierIdx = floorMod(hmacByte(hmac(seed, pkg + ":carrier")), CARRIERS.length);
        p.mcc = CARRIERS[carrierIdx][0];
        p.simCountry = CARRIERS[carrierIdx][1];
        p.carrierName = CARRIERS[carrierIdx][2];
        p.networkCountry = p.simCountry;
        p.mnc = String.format(Locale.US, "%02d",
                floorMod(hmacByte(hmac(seed, pkg + ":mnc")), 100));
        p.imsi = p.mcc + p.mnc + digits(hmac(seed, pkg + ":imsi"), 10);

        p.gsfId = toHex(hmac(seed, pkg + ":gsf"), 16);
        p.oaid = uuidFrom(hmac(seed, pkg + ":oaid")).toString();
        p.bootId = uuidFrom(hmac(seed, pkg + ":boot_id")).toString();

        int devIdx = floorMod(hmacByte(hmac(seed, pkg + ":device")), DEVICES.length);
        p.buildBrand = DEVICES[devIdx][0];
        p.buildModel = DEVICES[devIdx][1];
        p.buildManufacturer = DEVICES[devIdx][2];
        String release = (hmacByte(hmac(seed, pkg + ":rel")) % 2 == 0) ? "14" : "15";
        p.sdkInt = "14".equals(release) ? "34" : "35";
        String buildId = "AP2A." + digits(hmac(seed, pkg + ":buildid"), 6) + "."
                + toHex(hmac(seed, pkg + ":incremental"), 3).toUpperCase(Locale.US);
        p.buildFingerprint = p.buildBrand + "/" + p.buildModel + "/" + p.buildModel + ":"
                + release + "/" + buildId + "/1:user/release-keys";
        p.buildBootloader = "slider-" + digits(hmac(seed, pkg + ":bootloader"), 6);
        p.buildRadio = "g5300g-" + digits(hmac(seed, pkg + ":radio"), 8);

        p.deviceSeedB64 = seedB64;
        return p;
    }

    private static final String HEX = "0123456789abcdef";

    /** mcc, ISO country, carrier name. Mirrors patcher IdentityGenerator. */
    private static final String[][] CARRIERS = {
            {"310", "us", "T-Mobile"},
            {"234", "gb", "Vodafone UK"},
            {"262", "de", "Telekom.de"},
            {"208", "fr", "Orange F"},
            {"404", "in", "Airtel"},
            {"621", "ng", "MTN Nigeria"},
            {"639", "ke", "Safaricom"},
            {"655", "za", "Vodacom"},
    };

    /** brand, model, manufacturer. Mirrors patcher IdentityGenerator. */
    private static final String[][] DEVICES = {
            {"samsung", "SM-S918B", "Samsung"},
            {"google", "Pixel 8", "Google"},
            {"Xiaomi", "23127PN0CC", "Xiaomi"},
            {"OnePlus", "CPH2581", "OnePlus"},
            {"OPPO", "CPH2609", "OPPO"},
            {"vivo", "V2324", "vivo"},
            {"motorola", "moto g84 5G", "motorola"},
            {"HONOR", "ALI-NX1", "HONOR"},
    };

    /** Applies clone-time identities on the profile. Returns true when anything changed. */
    private static boolean applyOverrides(VirtualDeviceProfile p, Map<String, String> m) {
        boolean changed = false;
        String v;
        v = clean(m.get("android_id"));
        if (v != null && isHex(v.toLowerCase(Locale.US), 16)) {
            v = v.toLowerCase(Locale.US);
            if (!v.equals(p.androidId)) {
                p.androidId = v;
                changed = true;
            }
        }
        v = clean(m.get("advertising_id"));
        if (v != null && !v.equals(p.advertisingId)) {
            p.advertisingId = v;
            changed = true;
        }
        v = clean(m.get("app_set_id"));
        if (v != null && !v.equals(p.appSetId)) {
            p.appSetId = v;
            changed = true;
        }
        v = clean(m.get("firebase_installation_id"));
        if (v != null && !v.equals(p.firebaseInstallationId)) {
            p.firebaseInstallationId = v;
            changed = true;
        }
        v = clean(m.get("imei"));
        if (v != null && !v.equals(p.imei)) {
            p.imei = v;
            changed = true;
        }
        v = clean(m.get("meid"));
        if (v != null && !v.equals(p.meid)) {
            p.meid = v;
            changed = true;
        }
        v = clean(m.get("serial_number"));
        if (v != null && !v.equals(p.serialNumber)) {
            p.serialNumber = v;
            changed = true;
        }
        v = clean(m.get("wifi_mac"));
        if (v == null) {
            v = clean(m.get("mac_address"));
        }
        if (v != null && !v.equals(p.wifiMac)) {
            p.wifiMac = v;
            changed = true;
        }
        v = clean(m.get("bluetooth_mac"));
        if (v != null && !v.equals(p.bluetoothMac)) {
            p.bluetoothMac = v;
            changed = true;
        }
        v = clean(m.get("bluetooth_name"));
        if (v == null) {
            v = clean(m.get("bt_name"));
        }
        if (v != null && !v.equals(p.bluetoothName)) {
            p.bluetoothName = v;
            changed = true;
        }
        v = clean(m.get("iccid"));
        if (v != null && !v.equals(p.iccid)) {
            p.iccid = v;
            changed = true;
        }
        v = clean(m.get("imsi"));
        if (v != null && !v.equals(p.imsi)) {
            p.imsi = v;
            changed = true;
        }
        v = clean(m.get("gsf_id"));
        if (v != null && !v.equals(p.gsfId)) {
            p.gsfId = v;
            changed = true;
        }
        v = clean(m.get("oaid"));
        if (v != null && !v.equals(p.oaid)) {
            p.oaid = v;
            changed = true;
        }
        v = clean(m.get("widevine_id"));
        if (v != null && !v.equals(p.widevineIdB64)) {
            p.widevineIdB64 = v;
            changed = true;
        }
        v = clean(m.get("boot_id"));
        if (v != null && !v.equals(p.bootId)) {
            p.bootId = v;
            changed = true;
        }
        v = clean(m.get("build_brand"));
        if (v != null && !v.equals(p.buildBrand)) {
            p.buildBrand = v;
            changed = true;
        }
        v = clean(m.get("build_model"));
        if (v != null && !v.equals(p.buildModel)) {
            p.buildModel = v;
            changed = true;
        }
        v = clean(m.get("build_manufacturer"));
        if (v != null && !v.equals(p.buildManufacturer)) {
            p.buildManufacturer = v;
            changed = true;
        }
        v = clean(m.get("build_fingerprint"));
        if (v != null && !v.equals(p.buildFingerprint)) {
            p.buildFingerprint = v;
            changed = true;
        }
        v = clean(m.get("build_bootloader"));
        if (v != null && !v.equals(p.buildBootloader)) {
            p.buildBootloader = v;
            changed = true;
        }
        v = clean(m.get("build_radio"));
        if (v != null && !v.equals(p.buildRadio)) {
            p.buildRadio = v;
            changed = true;
        }
        v = clean(m.get("sdk_int"));
        if (v != null && !v.equals(p.sdkInt)) {
            p.sdkInt = v;
            changed = true;
        }
        v = clean(m.get("carrier_name"));
        if (v != null && !v.equals(p.carrierName)) {
            p.carrierName = v;
            changed = true;
        }
        v = clean(m.get("mcc"));
        if (v != null && !v.equals(p.mcc)) {
            p.mcc = v;
            changed = true;
        }
        v = clean(m.get("mnc"));
        if (v != null && !v.equals(p.mnc)) {
            p.mnc = v;
            changed = true;
        }
        v = clean(m.get("sim_country"));
        if (v != null && !v.equals(p.simCountry)) {
            p.simCountry = v;
            changed = true;
        }
        v = clean(m.get("network_country"));
        if (v != null && !v.equals(p.networkCountry)) {
            p.networkCountry = v;
            changed = true;
        }
        v = clean(m.get("device_seed"));
        if (v != null && !v.equals(p.deviceSeedB64)) {
            p.deviceSeedB64 = v;
            changed = true;
        }
        return changed;
    }

    private static String clean(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    private static boolean isHex(String s, int len) {
        if (s == null || s.length() != len) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    private static String toHex(byte[] bytes, int maxHexChars) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            int v = b & 0xFF;
            sb.append(HEX.charAt(v >>> 4)).append(HEX.charAt(v & 0x0F));
            if (sb.length() >= maxHexChars) {
                break;
            }
        }
        return sb.substring(0, Math.min(sb.length(), maxHexChars));
    }

    private static String digits(byte[] bytes, int count) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (sb.length() < count) {
            sb.append((bytes[i++ % bytes.length] & 0xFF) % 10);
        }
        return sb.toString();
    }

    private static String base64Url(byte[] bytes, int length) {
        String raw = Base64.encodeToString(bytes,
                Base64.NO_WRAP | Base64.URL_SAFE | Base64.NO_PADDING);
        StringBuilder sb = new StringBuilder(raw);
        while (sb.length() < length) {
            sb.append('A');
        }
        return sb.substring(0, length);
    }

    private static int floorMod(int a, int b) {
        return ((a % b) + b) % b;
    }

    private static int hmacByte(byte[] bytes) {
        return bytes[0];
    }

    private static byte[] hmac(byte[] seed, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(seed, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            byte[] fallback = new byte[32];
            new SecureRandom().nextBytes(fallback);
            return fallback;
        }
    }

    /** Concatenated HMAC blocks to reach n deterministic bytes. */
    private static byte[] hmacChain(byte[] seed, String clonePkg, String purpose, int n) {
        byte[] out = new byte[n];
        int filled = 0;
        int block = 0;
        while (filled < n) {
            byte[] chunk = hmac(seed, clonePkg + ":" + purpose + ":" + block++);
            int len = Math.min(chunk.length, n - filled);
            System.arraycopy(chunk, 0, out, filled, len);
            filled += len;
        }
        return out;
    }

    /** UUID name-style from 16 bytes (version 4, IETF variant). */
    private static UUID uuidFrom(byte[] bytes) {
        if (bytes.length < 16) {
            byte[] grown = new byte[16];
            System.arraycopy(bytes, 0, grown, 0, bytes.length);
            bytes = grown;
        }
        byte[] bb = new byte[16];
        System.arraycopy(bytes, 0, bb, 0, 16);
        bb[6] = (byte) ((bb[6] & 0x0F) | 0x40);
        bb[8] = (byte) ((bb[8] & 0x3F) | 0x80);
        long msb = 0L;
        long lsb = 0L;
        for (int i = 0; i < 8; i++) {
            msb = (msb << 8) | (bb[i] & 0xFFL);
        }
        for (int i = 8; i < 16; i++) {
            lsb = (lsb << 8) | (bb[i] & 0xFFL);
        }
        return new UUID(msb, lsb);
    }

    /** 15-digit "35"-prefixed, Luhn-valid IMEI. */
    private static String buildImei(byte[] stream) {
        StringBuilder sb = new StringBuilder("35");
        int idx = 0;
        while (sb.length() < 14) {
            int d = (stream[idx++ % stream.length] & 0xFF) % 10;
            sb.append(d);
        }
        sb.append(luhnCheckDigit(sb.toString()));
        return sb.toString();
    }

    /** 19-digit "89"-prefixed ICCID (layered determinism, no checksum enforcement). */
    private static String buildIccid(byte[] stream) {
        StringBuilder sb = new StringBuilder("89");
        int idx = 0;
        while (sb.length() < 19) {
            int d = (stream[idx++ % stream.length] & 0xFF) % 10;
            sb.append(d);
        }
        return sb.toString();
    }

    /** 02:XX:XX:XX:XX:XX local-admin MAC. */
    private static String buildMac(byte[] stream) {
        StringBuilder sb = new StringBuilder("02");
        for (int i = 0; i < 5; i++) {
            int v = stream[i + 1] & 0xFF;
            sb.append(':');
            sb.append(HEX.charAt(v >>> 4)).append(HEX.charAt(v & 0x0F));
        }
        return sb.toString();
    }

    /** Luhn check digit for a numeric string whose rightmost digit would be doubled. */
    private static int luhnCheckDigit(String base) {
        int sum = 0;
        boolean doubleIt = true;
        for (int i = base.length() - 1; i >= 0; i--) {
            int d = base.charAt(i) - '0';
            if (doubleIt) {
                d *= 2;
                if (d > 9) {
                    d -= 9;
                }
            }
            sum += d;
            doubleIt = !doubleIt;
        }
        return (10 - (sum % 10)) % 10;
    }

    // ---------------------------------------------------------------------------------------------
    // (De)serialization — hand-rolled JSON, org.json-free for payload-dex binaries parity
    // ---------------------------------------------------------------------------------------------
    private static final class VirtualDeviceProfile {
        String androidId;
        String widevineIdB64;
        String advertisingId;
        String appSetId;
        String firebaseInstallationId;
        String imei;
        String meid;
        String iccid;
        String imsi;
        String wifiMac;
        String bluetoothMac;
        String bluetoothName;
        String serialNumber;
        String gsfId;
        String oaid;
        String bootId;
        String buildBrand;
        String buildModel;
        String buildManufacturer;
        String buildFingerprint;
        String buildBootloader;
        String buildRadio;
        String sdkInt;
        String carrierName;
        String mcc;
        String mnc;
        String simCountry;
        String networkCountry;
        String deviceSeedB64;
    }

    private static String toJson(VirtualDeviceProfile p) {
        return new StringBuilder()
                .append("{\"android_id\":\"").append(quote(p.androidId)).append('"')
                .append(",\"widevine_id\":\"").append(quote(p.widevineIdB64)).append('"')
                .append(",\"advertising_id\":\"").append(quote(p.advertisingId)).append('"')
                .append(",\"app_set_id\":\"").append(quote(p.appSetId)).append('"')
                .append(",\"firebase_installation_id\":\"").append(quote(p.firebaseInstallationId)).append('"')
                .append(",\"imei\":\"").append(quote(p.imei)).append('"')
                .append(",\"meid\":\"").append(quote(p.meid)).append('"')
                .append(",\"iccid\":\"").append(quote(p.iccid)).append('"')
                .append(",\"imsi\":\"").append(quote(p.imsi)).append('"')
                .append(",\"wifi_mac\":\"").append(quote(p.wifiMac)).append('"')
                .append(",\"mac_address\":\"").append(quote(p.wifiMac)).append('"')
                .append(",\"bluetooth_mac\":\"").append(quote(p.bluetoothMac)).append('"')
                .append(",\"bt_name\":\"").append(quote(p.bluetoothName)).append('"')
                .append(",\"serial_number\":\"").append(quote(p.serialNumber)).append('"')
                .append(",\"gsf_id\":\"").append(quote(p.gsfId)).append('"')
                .append(",\"oaid\":\"").append(quote(p.oaid)).append('"')
                .append(",\"boot_id\":\"").append(quote(p.bootId)).append('"')
                .append(",\"build_brand\":\"").append(quote(p.buildBrand)).append('"')
                .append(",\"build_model\":\"").append(quote(p.buildModel)).append('"')
                .append(",\"build_manufacturer\":\"").append(quote(p.buildManufacturer)).append('"')
                .append(",\"build_fingerprint\":\"").append(quote(p.buildFingerprint)).append('"')
                .append(",\"build_bootloader\":\"").append(quote(p.buildBootloader)).append('"')
                .append(",\"build_radio\":\"").append(quote(p.buildRadio)).append('"')
                .append(",\"sdk_int\":\"").append(quote(p.sdkInt)).append('"')
                .append(",\"carrier_name\":\"").append(quote(p.carrierName)).append('"')
                .append(",\"mcc\":\"").append(quote(p.mcc)).append('"')
                .append(",\"mnc\":\"").append(quote(p.mnc)).append('"')
                .append(",\"sim_country\":\"").append(quote(p.simCountry)).append('"')
                .append(",\"network_country\":\"").append(quote(p.networkCountry)).append('"')
                .append(",\"device_seed\":\"").append(quote(p.deviceSeedB64)).append('"')
                .append('}').toString();
    }

    /** All fields are engine-generated (hex/b64/uuid/nickname) — escaping is a pure formality. */
    private static String quote(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static VirtualDeviceProfile readProfile(File f) {
        if (!f.exists() || f.length() == 0) {
            return null;
        }
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return fromJson(bos.toString("UTF-8"));
        } catch (Throwable t) {
            Log.w(TAG, "Could not read identity profile; regenerating", t);
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static VirtualDeviceProfile fromJson(String json) {
        if (json == null || !json.contains("android_id")) {
            return null;
        }
        VirtualDeviceProfile p = new VirtualDeviceProfile();
        p.androidId = extract(json, "android_id");
        p.widevineIdB64 = extract(json, "widevine_id");
        p.advertisingId = extract(json, "advertising_id");
        p.appSetId = extract(json, "app_set_id");
        p.firebaseInstallationId = extract(json, "firebase_installation_id");
        p.imei = extract(json, "imei");
        p.meid = extract(json, "meid");
        p.iccid = extract(json, "iccid");
        p.imsi = extract(json, "imsi");
        p.wifiMac = extract(json, "wifi_mac");
        if (p.wifiMac == null) {
            p.wifiMac = extract(json, "mac_address");
        }
        p.bluetoothMac = extract(json, "bluetooth_mac");
        p.bluetoothName = extract(json, "bt_name");
        p.serialNumber = extract(json, "serial_number");
        p.gsfId = extract(json, "gsf_id");
        p.oaid = extract(json, "oaid");
        p.bootId = extract(json, "boot_id");
        p.buildBrand = extract(json, "build_brand");
        p.buildModel = extract(json, "build_model");
        p.buildManufacturer = extract(json, "build_manufacturer");
        p.buildFingerprint = extract(json, "build_fingerprint");
        p.buildBootloader = extract(json, "build_bootloader");
        p.buildRadio = extract(json, "build_radio");
        p.sdkInt = extract(json, "sdk_int");
        p.carrierName = extract(json, "carrier_name");
        p.mcc = extract(json, "mcc");
        p.mnc = extract(json, "mnc");
        p.simCountry = extract(json, "sim_country");
        p.networkCountry = extract(json, "network_country");
        p.deviceSeedB64 = extract(json, "device_seed");
        // Older profiles lack the new fields: regenerate so the full identity is available.
        if (p.androidId == null || p.widevineIdB64 == null || p.appSetId == null
                || p.buildModel == null || p.meid == null || p.imsi == null
                || p.firebaseInstallationId == null || p.oaid == null) {
            return null;
        }
        return p;
    }

    /** Extracts a top-level string field (without android.util.JsonReader; payload-dex parity). */
    private static String extract(String json, String field) {
        int k = json.indexOf("\"" + field + "\":\"");
        if (k < 0) {
            return null;
        }
        int start = k + field.length() + 4;
        int end = json.indexOf('"', start);
        if (end < 0) {
            return null;
        }
        return json.substring(start, end).replace("\\\\", "\\").replace("\\\"", "\"");
    }

    private static void writeProfile(File f, VirtualDeviceProfile p) {
        FileOutputStream out = null;
        try {
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            out = new FileOutputStream(f, false);
            out.write(toJson(p).getBytes(StandardCharsets.UTF_8));
            out.flush();
            // Lock down to owner read/write only (0600-style; writable for future re-derives).
            f.setReadable(false, false);
            f.setWritable(false, false);
            f.setExecutable(false, false);
            f.setReadable(true, true);
            f.setWritable(true, true);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to persist identity profile", t);
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // LSPlant hooks (each target individually guarded)
    // ---------------------------------------------------------------------------------------------
    private static void installLsplantHooks() {
        VirtualDeviceProfile p = sProfile;
        if (!dev.cloneforge.runtime.CloneRuntimeEngine.HAS_LSPLANT) {
            Log.i(TAG, "DeviceIdentityHook: profile persisted; ART identity hooks "
                    + "deferred (LSPlant unavailable)");
            return;
        }
        if (p == null) {
            Log.w(TAG, "DeviceIdentityHook: no profile; ART identity hooks skipped");
            return;
        }
        Log.i(TAG, "DeviceIdentityHook: installing ART identity hooks");

        // 1. Settings$NameValueCache.getStringForUser — android_id (static method).
        try {
            Class<?> nameValueCache =
                    Class.forName("android.provider.Settings$NameValueCache");
            for (Method m : nameValueCache.getDeclaredMethods()) {
                if (!"getStringForUser".equals(m.getName())) {
                    continue;
                }
                HookerHandler and = (hooker, args) -> {
                    for (Object arg : args) {
                        if ("android_id".equals(arg)) {
                            return p.androidId;
                        }
                    }
                    return hooker.invokeBackup(args);
                };
                if (Hooker.hook(m, and) != null) {
                    Log.i(TAG, "identity hook: Settings$NameValueCache.getStringForUser");
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "identity hook Settings$NameValueCache failed (skipped)", t);
        }

        // 2. TelephonyManager identity getters (IMEI, MEID, IMSI, ICCID, operator/carrier/country).
        installTelephonyIdentityHooks(p);

        // 3. MediaDrm.getPropertyByteArray — Widevine deviceUniqueId.
        try {
            for (Method m : android.media.MediaDrm.class.getDeclaredMethods()) {
                if (!"getPropertyByteArray".equals(m.getName())) {
                    continue;
                }
                HookerHandler wv = (hooker, args) -> {
                    for (Object arg : args) {
                        if (arg instanceof String && "deviceUniqueId".equals(arg)) {
                            byte[] widevine = getWidevineId();
                            if (widevine != null) {
                                return widevine;
                            }
                        }
                    }
                    return hooker.invokeBackup(args);
                };
                if (Hooker.hook(m, wv) != null) {
                    Log.i(TAG, "identity hook: MediaDrm.getPropertyByteArray");
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "identity hook MediaDrm failed (skipped)", t);
        }

        // 4. NetworkInterface.getHardwareAddress — Wi-Fi MAC bytes from profile.
        try {
            Method m = java.net.NetworkInterface.class
                    .getDeclaredMethod("getHardwareAddress");
            HookerHandler macBytes = (hooker, args) -> macBytesFromProfile(p.wifiMac);
            if (Hooker.hook(m, macBytes) != null) {
                Log.i(TAG, "identity hook: NetworkInterface.getHardwareAddress");
            }
        } catch (Throwable t) {
            Log.w(TAG, "identity hook NetworkInterface failed (skipped)", t);
        }

        // 5. WifiInfo.getMacAddress — Wi-Fi MAC string from profile.
        try {
            Method m = android.net.wifi.WifiInfo.class.getDeclaredMethod("getMacAddress");
            HookerHandler macStr = (hooker, args) -> p.wifiMac;
            if (Hooker.hook(m, macStr) != null) {
                Log.i(TAG, "identity hook: WifiInfo.getMacAddress");
            }
        } catch (Throwable t) {
            Log.w(TAG, "identity hook WifiInfo failed (skipped)", t);
        }

        // 6. GMS advertising id — present only on apps embedding Play Services.
        try {
            Class<?> adInfo = Class.forName(
                    "com.google.android.gms.ads.identifier.AdvertisingIdClient$Info");
            for (Method m : adInfo.getDeclaredMethods()) {
                if ("getId".equals(m.getName()) && m.getReturnType() == String.class
                        && m.getParameterCount() == 0) {
                    HookerHandler adv = (hooker, args) -> p.advertisingId;
                    if (Hooker.hook(m, adv) != null) {
                        Log.i(TAG, "identity hook: GMS AdvertisingIdClient$Info.getId");
                    }
                }
            }
        } catch (ClassNotFoundException absent) {
            Log.i(TAG, "GMS ads identifier classes not on classpath (skipped)");
        } catch (Throwable t) {
            Log.w(TAG, "identity hook GMS Ads failed (skipped)", t);
        }

        // 7. GMS App Set ID.
        try {
            Class<?> appSetInfo = Class.forName("com.google.android.gms.appset.AppSetIdInfo");
            for (Method m : appSetInfo.getDeclaredMethods()) {
                if ("getId".equals(m.getName()) && m.getReturnType() == String.class
                        && m.getParameterCount() == 0) {
                    HookerHandler appSet = (hooker, args) -> p.appSetId;
                    if (Hooker.hook(m, appSet) != null) {
                        Log.i(TAG, "identity hook: GMS AppSetIdInfo.getId");
                    }
                }
            }
        } catch (ClassNotFoundException absent) {
            Log.i(TAG, "GMS App Set ID classes not on classpath (skipped)");
        } catch (Throwable t) {
            Log.w(TAG, "identity hook GMS App Set ID failed (skipped)", t);
        }

        // 8. BluetoothAdapter.getName / getAddress.
        try {
            Class<?> btAdapter = Class.forName("android.bluetooth.BluetoothAdapter");
            for (Method m : btAdapter.getDeclaredMethods()) {
                if ("getName".equals(m.getName()) && m.getReturnType() == String.class
                        && m.getParameterCount() == 0) {
                    HookerHandler btName = (hooker, args) -> p.bluetoothName;
                    if (Hooker.hook(m, btName) != null) {
                        Log.i(TAG, "identity hook: BluetoothAdapter.getName");
                    }
                } else if ("getAddress".equals(m.getName()) && m.getReturnType() == String.class
                        && m.getParameterCount() == 0) {
                    HookerHandler btMac = (hooker, args) -> p.bluetoothMac;
                    if (Hooker.hook(m, btMac) != null) {
                        Log.i(TAG, "identity hook: BluetoothAdapter.getAddress");
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "identity hook BluetoothAdapter failed (skipped)", t);
        }

        // 9. Build.getSerial — synthetic hardware serial.
        try {
            for (Method m : android.os.Build.class.getDeclaredMethods()) {
                if ("getSerial".equals(m.getName()) && m.getReturnType() == String.class
                        && m.getParameterCount() == 0) {
                    HookerHandler serial = (hooker, args) -> p.serialNumber;
                    if (Hooker.hook(m, serial) != null) {
                        Log.i(TAG, "identity hook: Build.getSerial");
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "identity hook Build.getSerial failed (skipped)", t);
        }
    }

    /** TelephonyManager facade getters: IMEI, MEID, IMSI, ICCID, operator/carrier/country. */
    private static void installTelephonyIdentityHooks(VirtualDeviceProfile p) {
        try {
            for (Method m : android.telephony.TelephonyManager.class.getDeclaredMethods()) {
                String name = m.getName();
                if (m.getReturnType() != String.class) {
                    continue;
                }
                HookerHandler tel = null;
                if ("getImei".equals(name) || "getDeviceId".equals(name)) {
                    tel = (hooker, args) -> p.imei;
                } else if ("getMeid".equals(name)) {
                    tel = (hooker, args) -> p.meid;
                } else if ("getSubscriberId".equals(name)) {
                    tel = (hooker, args) -> p.imsi;
                } else if ("getSimSerialNumber".equals(name)) {
                    tel = (hooker, args) -> p.iccid;
                } else if ("getSimOperator".equals(name) || "getNetworkOperator".equals(name)) {
                    tel = (hooker, args) -> p.mcc + p.mnc;
                } else if ("getSimOperatorName".equals(name)
                        || "getNetworkOperatorName".equals(name)) {
                    tel = (hooker, args) -> p.carrierName;
                } else if ("getSimCountryIso".equals(name)) {
                    tel = (hooker, args) -> p.simCountry;
                } else if ("getNetworkCountryIso".equals(name)) {
                    tel = (hooker, args) -> p.networkCountry;
                }
                if (tel != null && Hooker.hook(m, tel) != null) {
                    Log.i(TAG, "identity hook: TelephonyManager#" + name
                            + "(" + m.getParameterCount() + " args)");
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "identity hook TelephonyManager failed (skipped)", t);
        }
    }

    /** Parses a MAC ("02:XX:...") into its 6 bytes, or null when unavailable. */
    private static byte[] macBytesFromProfile(String mac) {
        if (mac == null) {
            return null;
        }
        try {
            String[] parts = mac.split(":");
            byte[] out = new byte[6];
            for (int i = 0; i < 6 && i < parts.length; i++) {
                out[i] = (byte) Integer.parseInt(parts[i], 16);
            }
            return out;
        } catch (Throwable t) {
            return null;
        }
    }
}
