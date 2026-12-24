package dev.cloneforge.patcher.identity

import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Generates a fresh, per-clone virtual device identity used by the runtime identity hook.
 *
 * Every value is derived from a random 32-byte seed with HMAC-SHA256, keyed by the clone
 * package name, so two clones never share an identifier. The result is stored as the
 * "identity" object in assets/cloneforge/config.json and in the Clones history, so the clone
 * keeps its values across restarts and the user can inspect them in CloniX.
 */
object IdentityGenerator {

    private const val HEX = "0123456789abcdef"

    /** mcc, ISO country, carrier name. */
    private val CARRIERS = arrayOf(
        Triple("310", "us", "T-Mobile"),
        Triple("234", "gb", "Vodafone UK"),
        Triple("262", "de", "Telekom.de"),
        Triple("208", "fr", "Orange F"),
        Triple("404", "in", "Airtel"),
        Triple("621", "ng", "MTN Nigeria"),
        Triple("639", "ke", "Safaricom"),
        Triple("655", "za", "Vodacom")
    )

    /** brand, model, manufacturer. */
    private val DEVICES = arrayOf(
        Triple("samsung", "SM-S918B", "Samsung"),
        Triple("google", "Pixel 8", "Google"),
        Triple("Xiaomi", "23127PN0CC", "Xiaomi"),
        Triple("OnePlus", "CPH2581", "OnePlus"),
        Triple("OPPO", "CPH2609", "OPPO"),
        Triple("vivo", "V2324", "vivo"),
        Triple("motorola", "moto g84 5G", "motorola"),
        Triple("HONOR", "ALI-NX1", "HONOR")
    )

    fun generate(clonePkg: String): LinkedHashMap<String, String> {
        val seed = ByteArray(32)
        SecureRandom().nextBytes(seed)
        return generate(clonePkg, seed)
    }

    fun generate(clonePkg: String, seed: ByteArray): LinkedHashMap<String, String> {
        val pkg = clonePkg
        val out = LinkedHashMap<String, String>()

        out["device_seed"] = b64(seed)
        out["android_id"] = hex(hmac(seed, "$pkg:android_id"), 16)
        out["advertising_id"] = uuid(hmac(seed, "$pkg:advertising_id"))
        out["app_set_id"] = uuid(hmac(seed, "$pkg:app_set_id"))
        out["firebase_installation_id"] = base64Url(hmac(seed, "$pkg:fid"), 22)
        out["imei"] = buildImei(hmac(seed, "$pkg:imei"))
        out["meid"] = "A0" + hex(hmac(seed, "$pkg:meid"), 12).uppercase(Locale.US)
        out["serial_number"] = "CF" + hex(hmac(seed, "$pkg:serial"), 10).uppercase(Locale.US)

        val wifiMac = buildMac(hmac(seed, "$pkg:wifi_mac"))
        out["wifi_mac"] = wifiMac
        out["mac_address"] = wifiMac
        out["bluetooth_mac"] = buildMac(hmac(seed, "$pkg:bt_mac"))
        val btName = "CF-" + hex(hmac(seed, "$pkg:bt_name"), 6).uppercase(Locale.US)
        out["bluetooth_name"] = btName
        out["bt_name"] = btName

        out["iccid"] = buildIccid(hmac(seed, "$pkg:iccid"))

        val carrierIdx = floorMod(hmacByte(hmac(seed, "$pkg:carrier")), CARRIERS.size)
        val (mcc, country, carrier) = CARRIERS[carrierIdx]
        val mnc = String.format(Locale.US, "%02d", floorMod(hmacByte(hmac(seed, "$pkg:mnc")), 100))
        out["mcc"] = mcc
        out["mnc"] = mnc
        out["carrier_name"] = carrier
        out["sim_country"] = country
        out["network_country"] = country
        out["imsi"] = mcc + mnc + digits(hmac(seed, "$pkg:imsi"), 10)

        out["gsf_id"] = hex(hmac(seed, "$pkg:gsf"), 16)
        out["oaid"] = uuid(hmac(seed, "$pkg:oaid"))
        out["widevine_id"] = b64(hmacChain(seed, pkg, "widevine", 32))
        out["boot_id"] = uuid(hmac(seed, "$pkg:boot_id"))

        val devIdx = floorMod(hmacByte(hmac(seed, "$pkg:device")), DEVICES.size)
        val (brand, model, manufacturer) = DEVICES[devIdx]
        out["build_brand"] = brand
        out["build_model"] = model
        out["build_manufacturer"] = manufacturer
        val release = if (hmacByte(hmac(seed, "$pkg:rel")) % 2 == 0) "14" else "15"
        out["sdk_int"] = if (release == "14") "34" else "35"
        val buildId = "AP2A." + digits(hmac(seed, "$pkg:buildid"), 6) + "." +
            hex(hmac(seed, "$pkg:incremental"), 3).uppercase(Locale.US)
        out["build_fingerprint"] = "$brand/$model/$model:$release/$buildId/1:user/release-keys"
        out["build_bootloader"] = "slider-" + digits(hmac(seed, "$pkg:bootloader"), 6)
        out["build_radio"] = "g5300g-" + digits(hmac(seed, "$pkg:radio"), 8)
        return out
    }

    // ---- helpers -------------------------------------------------------------

    private fun hmac(seed: ByteArray, data: String): ByteArray {
        return try {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(seed, "HmacSHA256"))
            mac.doFinal(data.toByteArray(Charsets.UTF_8))
        } catch (t: Throwable) {
            val fallback = ByteArray(32)
            SecureRandom().nextBytes(fallback)
            fallback
        }
    }

    private fun hmacChain(seed: ByteArray, pkg: String, purpose: String, n: Int): ByteArray {
        val out = ByteArray(n)
        var filled = 0
        var block = 0
        while (filled < n) {
            val chunk = hmac(seed, "$pkg:$purpose:${block++}")
            val len = minOf(chunk.size, n - filled)
            System.arraycopy(chunk, 0, out, filled, len)
            filled += len
        }
        return out
    }

    private fun floorMod(a: Int, b: Int): Int = ((a % b) + b) % b

    private fun hmacByte(bytes: ByteArray): Int = bytes[0].toInt()

    private fun hex(bytes: ByteArray, maxChars: Int): String {
        val sb = StringBuilder()
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
            if (sb.length >= maxChars) break
        }
        return sb.substring(0, minOf(sb.length, maxChars))
    }

    private fun digits(bytes: ByteArray, count: Int): String {
        val sb = StringBuilder()
        var i = 0
        while (sb.length < count) {
            sb.append((bytes[i++ % bytes.size].toInt() and 0xFF) % 10)
        }
        return sb.toString()
    }

    private fun b64(bytes: ByteArray): String =
        android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)

    private fun base64Url(bytes: ByteArray, length: Int): String {
        val raw = android.util.Base64.encodeToString(
            bytes, android.util.Base64.NO_WRAP or android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING
        )
        return raw.take(length).padEnd(length, 'A')
    }

    private fun uuid(bytes: ByteArray): String {
        val bb = ByteArray(16)
        System.arraycopy(bytes, 0, bb, 0, minOf(16, bytes.size))
        bb[6] = ((bb[6].toInt() and 0x0F) or 0x40).toByte()
        bb[8] = ((bb[8].toInt() and 0x3F) or 0x80).toByte()
        var msb = 0L
        var lsb = 0L
        for (i in 0 until 8) msb = (msb shl 8) or (bb[i].toLong() and 0xFF)
        for (i in 8 until 16) lsb = (lsb shl 8) or (bb[i].toLong() and 0xFF)
        return java.util.UUID(msb, lsb).toString()
    }

    private fun buildImei(stream: ByteArray): String {
        val sb = StringBuilder("35")
        var idx = 0
        while (sb.length < 14) {
            sb.append((stream[idx++ % stream.size].toInt() and 0xFF) % 10)
        }
        sb.append(luhnCheckDigit(sb.toString()))
        return sb.toString()
    }

    private fun buildIccid(stream: ByteArray): String {
        val sb = StringBuilder("89")
        var idx = 0
        while (sb.length < 19) {
            sb.append((stream[idx++ % stream.size].toInt() and 0xFF) % 10)
        }
        return sb.toString()
    }

    private fun buildMac(stream: ByteArray): String {
        val sb = StringBuilder("02")
        for (i in 0 until 5) {
            val v = stream[i + 1].toInt() and 0xFF
            sb.append(':')
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    private fun luhnCheckDigit(base: String): Int {
        var sum = 0
        var doubleIt = true
        for (i in base.length - 1 downTo 0) {
            var d = base[i] - '0'
            if (doubleIt) {
                d *= 2
                if (d > 9) d -= 9
            }
            sum += d
            doubleIt = !doubleIt
        }
        return (10 - (sum % 10)) % 10
    }
}
