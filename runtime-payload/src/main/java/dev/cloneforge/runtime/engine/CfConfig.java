package dev.cloneforge.runtime.engine;

import android.util.JsonReader;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * Parsed form of assets/cloneforge/config.json (written by the CloneForge builder pipeline):
 * <pre>
 * {"engine_version":"2.0.0",
 *  "orig_pkg":"com.target.app",
 *  "clone_pkg":"com.target.app.cf001",
 *  "clone_suffix":"cf001",
 *  "authority_map":{...},
 *  "permission_map":{...}}
 * </pre>
 */
public final class CfConfig {

    public String engineVersion = "";
    public String origPkg = "";
    public String clonePkg = "";
    public String cloneSuffix = "";
    public String origApplication = "";
    public String origFactory = "";
    public Map<String, String> authorityMap = new HashMap<>();
    public Map<String, String> permissionMap = new HashMap<>();
    public Map<String, String> accountTypeMap = new HashMap<>();
    /** Identity generated at clone time (config.json "identity"); empty on old clones. */
    public Map<String, String> identityMap = new HashMap<>();
    public String androidIdOverride = "";
    /** True when the clone carries RECEIVE_SMS for the SMS Retriever OTP fallback. */
    public boolean smsRetrieverFallback = false;
    public String proxyHost = "";
    public int proxyPort = 0;
    public String proxyUser = "";
    public String proxyPassword = "";

    public CfConfig() {
    }

    /** Parses config.json from a stream using android.util.JsonReader. Never throws. */
    public static CfConfig parse(InputStream in) {
        CfConfig cfg = new CfConfig();
        if (in == null) {
            return cfg;
        }
        JsonReader reader = new JsonReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        try {
            reader.beginObject();
            while (reader.hasNext()) {
                String name = reader.nextName();
                if ("engine_version".equals(name)) {
                    cfg.engineVersion = reader.nextString();
                } else if ("orig_pkg".equals(name)) {
                    cfg.origPkg = reader.nextString();
                } else if ("clone_pkg".equals(name)) {
                    cfg.clonePkg = reader.nextString();
                } else if ("clone_suffix".equals(name)) {
                    cfg.cloneSuffix = reader.nextString();
                } else if ("orig_application".equals(name)) {
                    cfg.origApplication = reader.nextString();
                } else if ("orig_factory".equals(name)) {
                    cfg.origFactory = reader.nextString();
                } else if ("authority_map".equals(name)) {
                    cfg.authorityMap = readStringMap(reader);
                } else if ("permission_map".equals(name)) {
                    cfg.permissionMap = readStringMap(reader);
                } else if ("account_type_map".equals(name)) {
                    cfg.accountTypeMap = readStringMap(reader);
                } else if ("identity".equals(name)) {
                    cfg.identityMap = readStringMap(reader);
                } else if ("android_id".equals(name)) {
                    cfg.androidIdOverride = reader.nextString();
                } else if ("sms_retriever_fallback".equals(name)) {
                    try {
                        cfg.smsRetrieverFallback = reader.nextBoolean();
                    } catch (Throwable ignored) {
                        reader.skipValue();
                    }
                } else if ("proxy_host".equals(name)) {
                    cfg.proxyHost = reader.nextString();
                } else if ("proxy_port".equals(name)) {
                    String port = reader.nextString();
                    try {
                        cfg.proxyPort = Integer.parseInt(port.trim());
                    } catch (Throwable ignored) {
                        cfg.proxyPort = 0;
                    }
                } else if ("proxy_user".equals(name)) {
                    cfg.proxyUser = reader.nextString();
                } else if ("proxy_pass".equals(name)) {
                    cfg.proxyPassword = reader.nextString();
                } else {
                    reader.skipValue();
                }
            }
            reader.endObject();
        } catch (Exception e) {
            // Malformed config: keep defaults; hooks degrade accordingly.
        }
        return cfg;
    }

    private static Map<String, String> readStringMap(JsonReader reader) throws IOException {
        Map<String, String> map = new HashMap<>();
        reader.beginObject();
        while (reader.hasNext()) {
            String key = reader.nextName();
            String value = reader.nextString();
            map.put(key, value);
        }
        reader.endObject();
        return map;
    }
}
