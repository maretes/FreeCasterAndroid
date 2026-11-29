package com.freecaster.app

import android.net.Uri

/** Type of a detected video + the MIME type we pass to the Chromecast. */
enum class VideoKind(val label: String, val mime: String) {
    HLS("HLS", "application/x-mpegurl"),
    DASH("DASH", "application/dash+xml"),
    SMOOTH("Smooth", "application/vnd.ms-sstr+xml"),
    MP4("MP4", "video/mp4"),
    WEBM("WebM", "video/webm"),
    MKV("MKV", "video/x-matroska"),
    MOV("MOV", "video/quicktime"),
    FLV("FLV", "video/x-flv"),
    AVI("AVI", "video/x-msvideo"),
    OTHER("Video", "video/mp4");

    /** Streaming manifest rather than a single file. */
    val isStream: Boolean get() = this == HLS || this == DASH || this == SMOOTH
}

data class DetectedVideo(
    val url: String,
    val kind: VideoKind,
    /** Headers the browser used to request the video (Referer, Cookie, User-Agent...). */
    val headers: Map<String, String>,
    /** Seconds; [VideoProbe.LIVE] for live streams; null while unknown. */
    val duration: Double? = null,
    /** Picture height in pixels (1080 for 1080p), null while unknown. */
    val height: Int? = null,
    /** HLS master / DASH: the player picks the quality itself, [height] is the best one. */
    val adaptive: Boolean = false,
) {
    /** Shorter than a minute: most likely an ad or a promo. */
    val isShort: Boolean get() = duration != null && duration >= 0 && duration < 60
}

object VideoDetector {
    /** Tells from the URL whether it is a video. Segments (.ts / .m4s) are ignored. */
    fun classify(url: String): VideoKind? {
        if (!url.startsWith("http")) return null
        val lower = url.lowercase()
        val path = try {
            Uri.parse(url).path?.lowercase() ?: ""
        } catch (e: Exception) {
            ""
        }
        return when {
            path.endsWith(".m3u8") || lower.contains(".m3u8") || hlsHint.containsMatchIn(lower) -> VideoKind.HLS
            path.endsWith(".mpd") || dashHint.containsMatchIn(lower) -> VideoKind.DASH
            // Azure / IIS Smooth Streaming: .../video.ism/Manifest
            smooth.containsMatchIn(path) -> VideoKind.SMOOTH
            path.endsWith(".mp4") || path.endsWith(".m4v") || path.endsWith(".3gp") -> VideoKind.MP4
            path.endsWith(".webm") -> VideoKind.WEBM
            path.endsWith(".mkv") -> VideoKind.MKV
            path.endsWith(".mov") -> VideoKind.MOV
            path.endsWith(".flv") -> VideoKind.FLV
            path.endsWith(".avi") -> VideoKind.AVI
            else -> null
        }
    }

    // Manifests without the usual extension: ?format=m3u8, (format=m3u8-aapl), /hls/master, /dash/manifest
    private val hlsHint = Regex("format=m3u8|\\(format=m3u8|/hls/(master|playlist|index)(\\.|/|$|\\?)")
    private val dashHint = Regex("format=mpd|\\(format=mpd|/dash/(manifest|master)(\\.|/|$|\\?)")
    private val smooth = Regex("\\.isml?/manifest$")

    /** Tells the kind from the first bytes of the file; null if they don't say. */
    fun sniff(head: ByteArray): VideoKind? {
        val text = String(head, Charsets.ISO_8859_1)
        val t = text.trimStart('\u00EF', '\u00BB', '\u00BF', ' ', '\t', '\r', '\n')
        return when {
            t.startsWith("#EXTM3U") -> VideoKind.HLS
            t.contains("<MPD") -> VideoKind.DASH
            // Smooth Streaming manifests are often UTF-16
            t.contains("<SmoothStreamingMedia") ||
                String(head, Charsets.UTF_16).contains("<SmoothStreamingMedia") -> VideoKind.SMOOTH
            text.length >= 8 && text.substring(4, 8) == "ftyp" ->
                if (text.substring(8, minOf(12, text.length)) == "qt  ") VideoKind.MOV else VideoKind.MP4
            text.startsWith("\u001A\u0045\u00DF\u00A3") ->
                if (text.contains("webm")) VideoKind.WEBM else VideoKind.MKV
            text.startsWith("FLV") -> VideoKind.FLV
            text.startsWith("RIFF") && text.length >= 12 && text.substring(8, 12) == "AVI " -> VideoKind.AVI
            else -> null
        }
    }

    /** JS that looks for <video> on the page (in all frames) and reports to the app. */
    const val SCAN_JS = """
(function(){
  if (window.__freeCaster) return; window.__freeCaster = 1;
  function report(s, d, h){
    if (s && s.indexOf('http') === 0) { try { CasterBridge.onVideo(s, location.href, d, h || 0); } catch(e){} }
  }
  // Duration: seconds, -1 live stream, -2 not known yet
  function dur(v){
    var d = v && v.duration;
    if (d === Infinity) return -1;
    return (typeof d === 'number' && isFinite(d) && d > 0) ? d : -2;
  }
  function scan(){
    try {
      document.querySelectorAll('video, audio').forEach(function(v){
        var d = dur(v);
        var h = v.videoHeight || 0; // height of what is actually playing
        report(v.currentSrc || v.src, d, h);
        v.querySelectorAll('source').forEach(function(s){ report(s.src, d, 0); });
      });
    } catch(e){}
  }
  setInterval(scan, 2000);
  document.addEventListener('play', scan, true);
  document.addEventListener('loadedmetadata', scan, true);
})();
"""
}
