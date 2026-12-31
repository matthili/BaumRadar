package org.viennatools.mafue.baumradar.app.routing

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Generiert und teilt GPX-Dateien (GPS Exchange Format) für berechnete Routen.
 *
 * GPX 1.1 ist ein standardisiertes XML-Format, das von praktisch allen
 * Navigations-Apps und GPS-Geräten unterstützt wird. Damit können
 * allergenfreie Routen exportiert und in externen Apps weiterverwendet werden.
 */
object GpxGenerator {

    /**
     * Erzeugt einen GPX-1.1-konformen XML-String aus einem Routenergebnis.
     *
     * @param now Erstellungszeitpunkt für den `<time>`-Metadaten-Stempel; injizierbar,
     *   damit der Test die (immer UTC-)Formatierung deterministisch prüfen kann.
     */
    fun generateGpxString(route: RouteResult, now: Date = Date()): String {
        val sb = java.lang.StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append(
            "<gpx version=\"1.1\" creator=\"BaumRadar\"" +
                " xmlns=\"http://www.topografix.com/GPX/1/1\"" +
                " xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\"" +
                " xsi:schemaLocation=\"http://www.topografix.com/GPX/1/1 http://www.topografix.com/GPX/1/1/gpx.xsd\">\n"
        )
        sb.append("  <metadata>\n")
        sb.append("    <name>BaumRadar Allergie-Route</name>\n")
        // Der `<time>`-Stempel MUSS in UTC stehen: das 'Z' im Muster kennzeichnet Zulu-Zeit.
        // Ohne explizite UTC-Zeitzone würde SimpleDateFormat die lokale Gerätezeit nehmen
        // und sie fälschlich als UTC auszeichnen (Offset-Fehler, z. B. +2 h in Wien).
        val timestamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(now)
        sb.append("    <time>$timestamp</time>\n")
        sb.append("  </metadata>\n")
        sb.append("  <trk>\n")
        sb.append("    <name>Sichere Route</name>\n")
        sb.append("    <trkseg>\n")
        
        for (point in route.polylinePoints) {
            sb.append("      <trkpt lat=\"${point.first}\" lon=\"${point.second}\"></trkpt>\n")
        }
        
        sb.append("    </trkseg>\n")
        sb.append("  </trk>\n")
        sb.append("</gpx>\n")
        return sb.toString()
    }

    /**
     * Speichert die Route als GPX-Datei und öffnet den Android-Share-Dialog.
     *
     * Die Datei wird im Cache-Verzeichnis gespeichert und über einen FileProvider
     * geteilt. FileProvider erzeugt eine `content://`-URI, die anderen Apps
     * temporären Lesezugriff gewährt – sicherer als direkte Dateipfade.
     *
     * @param textDesc Beschreibungstext, der zusammen mit der Datei geteilt wird
     */
    fun shareGpxRoute(context: Context, route: RouteResult, textDesc: String) {
        val gpxData = generateGpxString(route)
        
        // Write to cache dir
        val cachePath = File(context.cacheDir, "routes")
        cachePath.mkdir()
        val gpxFile = File(cachePath, "allergie_route.gpx")
        gpxFile.writeText(gpxData)

        // Generate Content URI
        val contentUri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", gpxFile)

        val shareIntent = Intent().apply {
            action = Intent.ACTION_SEND
            putExtra(Intent.EXTRA_STREAM, contentUri)
            putExtra(Intent.EXTRA_TEXT, textDesc)
            type = "application/gpx+xml"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        context.startActivity(Intent.createChooser(shareIntent, "Route teilen mit..."))
    }
}
