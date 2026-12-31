package io.github.brianm998.keylapse.engine.adobe

import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.math.roundToInt

/** Per-frame values. A null [temperatureKelvin] keeps the camera's white balance. */
data class XmpFrameSettings(
    val exposureEv: Double,
    val temperatureKelvin: Double? = null,
    val tint: Double = 0.0,
    /** Other scalar controls by Camera Raw name (see [AdobeControls]); each is written as a whole number. */
    val scalars: Map<String, Double> = emptyMap(),
)

/**
 * Writes Camera Raw sidecars for Adobe DNG Converter and Photoshop. [processVersion] is fixed per writer,
 * so every frame of a render gets the same one. Only 11.0 was tested [TESTED].
 *
 * DNG sources: the ADOBE-1 spike took no measurements, so a DNG is reported unsupported.
 * Exposure keeps two decimals, as in the tested template; more are [UNTESTED].
 */
class XmpWriter(private val processVersion: String = DEFAULT_PROCESS_VERSION) {

    /**
     * Writes `<raw name without extension>.xmp` in [workFolder] and returns its path. [userSidecar], if it
     * exists, is only read; the result is a new file in the working folder. A DNG is accepted only when
     * [isProxy] says it is a Keylapse proxy.
     */
    fun write(rawName: String, workFolder: Path, settings: XmpFrameSettings, userSidecar: Path? = null, isProxy: Boolean = false): Path {
        require(rawName.isNotBlank() && !rawName.contains('/') && !rawName.contains('\\') && rawName != "." && rawName != "..") {
            "Not a plain file name: $rawName"
        }
        require(isProxy || !isDng(rawName)) { DNG_UNSUPPORTED }
        val stem = rawName.substringBeforeLast('.', rawName)
        val target = workFolder.resolve("$stem.xmp")
        if (userSidecar != null && Files.exists(userSidecar) && Files.exists(target) && Files.isSameFile(userSidecar, target)) {
            throw IllegalArgumentException("Refusing to write over the user's sidecar: $userSidecar")
        }
        val doc = if (userSidecar != null && Files.isRegularFile(userSidecar)) {
            XmpDocument.parse(Files.readAllBytes(userSidecar))
        } else {
            XmpDocument.parse(TEMPLATE)
        }
        apply(doc, settings)
        Files.createDirectories(workFolder)
        val tmp = Files.createTempFile(workFolder, ".$stem", ".xmp.tmp")
        try {
            Files.write(tmp, doc.serialize().toByteArray(Charsets.UTF_8))
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
        return target
    }

    /** Sets only the controlled values on [doc]. */
    fun apply(doc: XmpDocument, settings: XmpFrameSettings) {
        fun put(local: String, value: String) = doc.set(XmpDocument.CRS, "crs", local, value)
        put("ProcessVersion", processVersion)
        put("HasSettings", "True")
        put("AlreadyApplied", "False")
        put("Exposure2012", formatExposure(settings.exposureEv))
        for ((key, value) in settings.scalars) {
            val spec = requireNotNull(AdobeControls.spec(key)) { "Unknown Adobe control: $key" }
            require(spec.shared == null) { "$key is not a plain scalar control" }
            put(key, formatScalar(spec, value))
        }
        val kelvin = settings.temperatureKelvin
        if (kelvin == null) {
            put("WhiteBalance", "As Shot")
            doc.remove(XmpDocument.CRS, "Temperature")
            doc.remove(XmpDocument.CRS, "Tint")
        } else {
            put("WhiteBalance", "Custom")
            put("Temperature", formatKelvin(kelvin))
            put("Tint", formatTint(settings.tint))
        }
    }

    companion object {
        const val DEFAULT_PROCESS_VERSION = "11.0"
        const val MIN_EXPOSURE = -5.0
        const val MAX_EXPOSURE = 5.0
        const val DNG_UNSUPPORTED = "DNG sources are not supported by the Adobe engine: the ADOBE-1 spike proved nothing for them"

        fun isDng(name: String) = name.endsWith(".dng", ignoreCase = true)

        /** Clamped to -5..+5, two decimals (the tested template), always signed, never "-0.00". */
        fun formatExposure(ev: Double): String {
            require(ev.isFinite()) { "Exposure is not a number" }
            val v = BigDecimal(ev.coerceIn(MIN_EXPOSURE, MAX_EXPOSURE)).setScale(2, RoundingMode.HALF_EVEN)
            return if (v.signum() < 0) v.toPlainString() else "+" + v.abs().toPlainString()
        }

        fun formatKelvin(kelvin: Double): String {
            require(kelvin.isFinite() && kelvin > 0) { "Temperature must be positive kelvin" }
            return kelvin.roundToInt().toString()
        }

        /** A whole number inside the control's range; a value outside it is an error, not clamped. */
        fun formatScalar(spec: io.github.brianm998.keylapse.engine.ControlSpec, value: Double): String {
            require(value.isFinite() && value in spec.min..spec.max) { "Invalid ${spec.key}: $value" }
            return value.roundToInt().toString()
        }

        fun formatTint(tint: Double): String {
            require(tint.isFinite()) { "Tint is not a number" }
            return tint.roundToInt().toString()
        }

        private val TEMPLATE = """<?xpacket begin="${'﻿'}" id="W5M0MpCehiHzreSzNTczkc9d"?>
<x:xmpmeta xmlns:x="adobe:ns:meta/">
 <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
  <rdf:Description rdf:about=""
    xmlns:crs="http://ns.adobe.com/camera-raw-settings/1.0/"
    crs:Version="15.4"
    crs:ProcessVersion="11.0"
    crs:WhiteBalance="As Shot"
    crs:Exposure2012="+0.00"
    crs:Contrast2012="0"
    crs:Highlights2012="0"
    crs:Shadows2012="0"
    crs:Whites2012="0"
    crs:Blacks2012="0"
    crs:Sharpness="0"
    crs:LuminanceSmoothing="0"
    crs:ColorNoiseReduction="0"
    crs:ToneCurveName2012="Linear"
    crs:HasSettings="True"
    crs:AlreadyApplied="False"/>
 </rdf:RDF>
</x:xmpmeta>
<?xpacket end="w"?>
"""
    }
}
