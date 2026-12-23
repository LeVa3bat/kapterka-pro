package com.example.util

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Структура данных для экспорта в официальный Excel (.xlsx)
 */
data class ExcelReportData(
    val sheetName: String,
    val title: String,
    val subtitle: String = "",
    val details: List<Pair<String, String>> = emptyList(),
    val headers: List<String>,
    val colWidthsChars: List<Double> = emptyList(),
    val rows: List<List<String>>,
    val totalRow: List<String>? = null,
    val signers: List<Triple<String, String, String>> = emptyList(),
    val approvalLines: List<String> = emptyList(),
    val formCodeRows: List<Pair<String, String>> = emptyList(),
    val sectionRowIndices: Set<Int> = emptySet(),
    val extraFooterRows: List<List<String>> = emptyList(),
    val showColumnNumbers: Boolean = true
)

object ExcelExportHelper {

    /**
     * Создает стандартный файл OpenXML Spreadsheet (.xlsx) без сторонних тяжелых библиотек.
     * Открывается во всех версиях Microsoft Excel, LibreOffice, WPS Office, МойОфис и Таблицах Google.
     */
    fun generateXlsxBytes(data: ExcelReportData): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zip ->
            zip.putNextEntry(ZipEntry("[Content_Types].xml"))
            zip.write(contentTypesXml.toByteArray(StandardCharsets.UTF_8))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("_rels/.rels"))
            zip.write(rootRelsXml.toByteArray(StandardCharsets.UTF_8))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("xl/workbook.xml"))
            zip.write(workbookXml(data.sheetName).toByteArray(StandardCharsets.UTF_8))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("xl/_rels/workbook.xml.rels"))
            zip.write(workbookRelsXml.toByteArray(StandardCharsets.UTF_8))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("xl/styles.xml"))
            zip.write(stylesXml.toByteArray(StandardCharsets.UTF_8))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("xl/worksheets/sheet1.xml"))
            zip.write(sheetXml(data).toByteArray(StandardCharsets.UTF_8))
            zip.closeEntry()
        }
        return bos.toByteArray()
    }

    private fun escapeXml(s: String): String {
        val cleaned = buildString(s.length) {
            for (ch in s) {
                val code = ch.code
                val valid = code == 0x9 || code == 0xA || code == 0xD || code >= 0x20
                if (valid) append(ch)
            }
        }
        return cleaned.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }

    private fun parsePureNumber(raw: String): String? {
        val clean = raw.replace(" ", "").replace("\u00A0", "").replace(",", ".")
        if (!clean.matches(Regex("^-?\\d+(?:\\.\\d+)?$"))) return null
        val unsigned = clean.removePrefix("-")
        // Keep leading-zero codes like "0504042" or "001" as text so Excel doesn't drop zeros.
        if (unsigned.length > 1 && unsigned.startsWith("0") && !unsigned.startsWith("0.")) return null
        val d = clean.toDoubleOrNull() ?: return null
        if (!d.isFinite()) return null
        return if (d % 1.0 == 0.0 && d >= Long.MIN_VALUE.toDouble() && d <= Long.MAX_VALUE.toDouble()) {
            d.toLong().toString()
        } else {
            clean
        }
    }

    /** Prevents spreadsheet formula injection while preserving plain text and punctuation. */
    private fun safeInlineText(raw: String): String {
        val trimmed = raw.trimStart()
        val needsGuard = trimmed.startsWith("=") || trimmed.startsWith("@") ||
            (trimmed.startsWith("+") && trimmed.toDoubleOrNull() == null) ||
            (trimmed.startsWith("-") && trimmed.length > 1 && trimmed.toDoubleOrNull() == null && trimmed != "-")
        return escapeXml(if (needsGuard) "'$raw" else raw)
    }

    private fun colLetter(colIdx: Int): String {
        var col = colIdx
        val sb = StringBuilder()
        while (col >= 0) {
            sb.insert(0, ('A'.code + (col % 26)).toChar())
            col = (col / 26) - 1
        }
        return sb.toString()
    }

    private val contentTypesXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
  <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
  <Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>
</Types>""".trimIndent()

    private val rootRelsXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
</Relationships>""".trimIndent()

    private fun workbookXml(sheetName: String): String {
        val safeName = escapeXml(
            sheetName.replace("[/\\\\?*\\]\\[:]".toRegex(), " ").trim().take(31).ifBlank { "Ведомость" }
        )
        return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
  <sheets>
    <sheet name="$safeName" sheetId="1" r:id="rId1"/>
  </sheets>
</workbook>""".trimIndent()
    }

    private val workbookRelsXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
  <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
</Relationships>""".trimIndent()

    /**
     * Styles:
     * 0: Normal
     * 1: Title (Bold 13pt, Centered)
     * 2: Subtitle (Bold 10pt, Centered)
     * 3: Header cell (Bold 9pt, Centered, Soft blue-gray fill #DCE6F2, thin border)
     * 4: Subheader / Col Numbers (8pt, Centered, #F1F5F9 fill, thin border)
     * 5: Data Text Left (9pt, Left align, thin border)
     * 6: Data Text Center (9pt, Center align, thin border)
     * 7: Data Text Right (9pt, Right align, thin border)
     * 8: Total Row Left (Bold 9pt, Left, #E8EEF7 fill, thin border)
     * 9: Total Row Right (Bold 9pt, Right, #E8EEF7 fill, thin border)
     * 10: Details label (Bold 9pt, Left)
     * 11: Details value (9pt, Left)
     * 12: Signature title (Bold 9pt, Left)
     * 13: Signature underline (9pt, Center, bottom border)
     * 14: Section Row (Bold 9pt, Left, #EEF4FF fill, thin border)
     * 15: Approval / Stamp right-aligned (9pt, Right)
     * 16: Form Code cell (Bold 8.5pt, Center, #F8FAFC fill, thin border)
     */
    private val stylesXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
  <fonts count="5">
    <font><sz val="9"/><name val="Calibri"/></font>
    <font><b/><sz val="13"/><name val="Calibri"/></font>
    <font><b/><sz val="10"/><name val="Calibri"/></font>
    <font><b/><sz val="9"/><name val="Calibri"/></font>
    <font><b/><sz val="8.5"/><name val="Calibri"/></font>
  </fonts>
  <fills count="7">
    <fill><patternFill patternType="none"/></fill>
    <fill><patternFill patternType="gray125"/></fill>
    <fill><patternFill patternType="solid"><fgColor rgb="FFDCE6F2"/></patternFill></fill>
    <fill><patternFill patternType="solid"><fgColor rgb="FFF1F5F9"/></patternFill></fill>
    <fill><patternFill patternType="solid"><fgColor rgb="FFE8EEF7"/></patternFill></fill>
    <fill><patternFill patternType="solid"><fgColor rgb="FFEEF4FF"/></patternFill></fill>
    <fill><patternFill patternType="solid"><fgColor rgb="FFF8FAFC"/></patternFill></fill>
  </fills>
  <borders count="3">
    <border><left/><right/><top/><bottom/></border>
    <border>
      <left style="thin"><color rgb="FF000000"/></left>
      <right style="thin"><color rgb="FF000000"/></right>
      <top style="thin"><color rgb="FF000000"/></top>
      <bottom style="thin"><color rgb="FF000000"/></bottom>
    </border>
    <border>
      <left/><right/><top/>
      <bottom style="thin"><color rgb="FF000000"/></bottom>
    </border>
  </borders>
  <cellStyleXfs count="1">
    <xf numFmtId="0" fontId="0" fillId="0" borderId="0"/>
  </cellStyleXfs>
  <cellXfs count="17">
    <xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/>
    <xf numFmtId="0" fontId="1" fillId="0" borderId="0" xfId="0"><alignment horizontal="center" vertical="center" wrapText="1"/></xf>
    <xf numFmtId="0" fontId="2" fillId="0" borderId="0" xfId="0"><alignment horizontal="center" vertical="center" wrapText="1"/></xf>
    <xf numFmtId="0" fontId="3" fillId="2" borderId="1" xfId="0"><alignment horizontal="center" vertical="center" wrapText="1"/></xf>
    <xf numFmtId="0" fontId="0" fillId="3" borderId="1" xfId="0"><alignment horizontal="center" vertical="center"/></xf>
    <xf numFmtId="0" fontId="0" fillId="0" borderId="1" xfId="0"><alignment horizontal="left" vertical="center" wrapText="1"/></xf>
    <xf numFmtId="0" fontId="0" fillId="0" borderId="1" xfId="0"><alignment horizontal="center" vertical="center" wrapText="1"/></xf>
    <xf numFmtId="0" fontId="0" fillId="0" borderId="1" xfId="0"><alignment horizontal="right" vertical="center"/></xf>
    <xf numFmtId="0" fontId="3" fillId="4" borderId="1" xfId="0"><alignment horizontal="left" vertical="center" wrapText="1"/></xf>
    <xf numFmtId="0" fontId="3" fillId="4" borderId="1" xfId="0"><alignment horizontal="right" vertical="center"/></xf>
    <xf numFmtId="0" fontId="3" fillId="0" borderId="0" xfId="0"><alignment horizontal="left" vertical="center"/></xf>
    <xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"><alignment horizontal="left" vertical="center" wrapText="1"/></xf>
    <xf numFmtId="0" fontId="3" fillId="0" borderId="0" xfId="0"><alignment horizontal="left" vertical="center"/></xf>
    <xf numFmtId="0" fontId="0" fillId="0" borderId="2" xfId="0"><alignment horizontal="center" vertical="center"/></xf>
    <xf numFmtId="0" fontId="3" fillId="5" borderId="1" xfId="0"><alignment horizontal="left" vertical="center" wrapText="1"/></xf>
    <xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"><alignment horizontal="right" vertical="center"/></xf>
    <xf numFmtId="0" fontId="4" fillId="6" borderId="1" xfId="0"><alignment horizontal="center" vertical="center"/></xf>
  </cellXfs>
</styleSheet>""".trimIndent()

    private fun sheetXml(data: ExcelReportData): String {
        val sb = StringBuilder()
        val merges = mutableListOf<String>()
        sb.append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        sb.append("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">""")
        sb.append("""<sheetPr><pageSetUpPr fitToPage="1"/></sheetPr>""")

        val colCount = maxOf(data.headers.size, 3)
        val lastColLetter = colLetter(colCount - 1)
        val rightBlockStartIdx = (colCount - 2).coerceAtLeast(1)
        val rightBlockStartLetter = colLetter(rightBlockStartIdx)

        // Column widths
        sb.append("<cols>")
        for (i in 0 until colCount) {
            val width = if (i < data.colWidthsChars.size) data.colWidthsChars[i] else 16.0
            val clampedWidth = width.coerceIn(7.0, 52.0)
            sb.append("""<col min="${i + 1}" max="${i + 1}" width="$clampedWidth" customWidth="1"/>""")
        }
        sb.append("</cols>")

        sb.append("<sheetData>")
        var rowNum = 1

        // 0. Optional Top-Right OKUD Code table & Approval Block
        val topRowsCount = maxOf(data.formCodeRows.size, data.approvalLines.size)
        if (topRowsCount > 0) {
            for (i in 0 until topRowsCount) {
                sb.append("""<row r="$rowNum" ht="16" customHeight="1">""")
                if (i < data.approvalLines.size) {
                    val approvalStyle = if (i == 0) 10 else 11
                    sb.append("""<c r="A$rowNum" s="$approvalStyle" t="inlineStr"><is><t>${safeInlineText(data.approvalLines[i])}</t></is></c>""")
                    if (rightBlockStartIdx > 1) {
                        merges.add("A$rowNum:${colLetter(rightBlockStartIdx - 1)}$rowNum")
                    }
                }
                if (i < data.formCodeRows.size) {
                    val (codeLabel, codeValue) = data.formCodeRows[i]
                    sb.append("""<c r="${rightBlockStartLetter}$rowNum" s="16" t="inlineStr"><is><t>${safeInlineText(codeLabel)}</t></is></c>""")
                    sb.append("""<c r="${lastColLetter}$rowNum" s="16" t="inlineStr"><is><t>${safeInlineText(codeValue)}</t></is></c>""")
                }
                sb.append("</row>")
                rowNum++
            }
            rowNum++ // Blank line before title
        }

        // 1. Title Row
        sb.append("""<row r="$rowNum" ht="26" customHeight="1">""")
        sb.append("""<c r="A$rowNum" s="1" t="inlineStr"><is><t>${safeInlineText(data.title)}</t></is></c>""")
        sb.append("</row>")
        merges.add("A$rowNum:${lastColLetter}$rowNum")
        rowNum++

        // 2. Subtitle Row
        if (data.subtitle.isNotBlank()) {
            sb.append("""<row r="$rowNum" ht="20" customHeight="1">""")
            sb.append("""<c r="A$rowNum" s="2" t="inlineStr"><is><t>${safeInlineText(data.subtitle)}</t></is></c>""")
            sb.append("</row>")
            merges.add("A$rowNum:${lastColLetter}$rowNum")
            rowNum++
        }

        // 3. Details (Воинская часть / Организация, Подразделение, МОЛ, Период)
        if (data.details.isNotEmpty()) {
            rowNum++
            for (d in data.details) {
                sb.append("""<row r="$rowNum" ht="18" customHeight="1">""")
                sb.append("""<c r="A$rowNum" s="10" t="inlineStr"><is><t>${safeInlineText(d.first)}</t></is></c>""")
                sb.append("""<c r="B$rowNum" s="11" t="inlineStr"><is><t>${safeInlineText(d.second)}</t></is></c>""")
                sb.append("</row>")
                if (colCount > 2) {
                    merges.add("B$rowNum:${lastColLetter}$rowNum")
                }
                rowNum++
            }
        }

        // Empty space before table
        rowNum++

        // 4. Headers
        sb.append("""<row r="$rowNum" ht="34" customHeight="1">""")
        for ((cIdx, h) in data.headers.withIndex()) {
            val ref = "${colLetter(cIdx)}$rowNum"
            sb.append("""<c r="$ref" s="3" t="inlineStr"><is><t>${safeInlineText(h)}</t></is></c>""")
        }
        sb.append("</row>")
        rowNum++

        // 5. Header column numbers (1, 2, 3...)
        if (data.showColumnNumbers) {
            sb.append("""<row r="$rowNum" ht="16" customHeight="1">""")
            for (cIdx in data.headers.indices) {
                val ref = "${colLetter(cIdx)}$rowNum"
                sb.append("""<c r="$ref" s="4"><v>${cIdx + 1}</v></c>""")
            }
            sb.append("</row>")
            rowNum++
        }

        // 6. Data rows
        for ((rowIdx, r) in data.rows.withIndex()) {
            val isSection = rowIdx in data.sectionRowIndices
            val rowHt = if (isSection) 22 else 20
            sb.append("""<row r="$rowNum" ht="$rowHt" customHeight="1">""")
            for (cIdx in 0 until data.headers.size) {
                val cellVal = if (cIdx < r.size) r[cIdx] else ""
                val ref = "${colLetter(cIdx)}$rowNum"

                if (isSection) {
                    sb.append("""<c r="$ref" s="14" t="inlineStr"><is><t>${safeInlineText(cellVal)}</t></is></c>""")
                } else {
                    val numStr = parsePureNumber(cellVal)
                    val styleId = when {
                        cIdx == 0 -> 6
                        cIdx == 1 -> 5
                        numStr != null -> 7
                        cellVal == "-" || cellVal == "—" -> 6
                        else -> 5
                    }
                    if (numStr != null && cIdx > 0) {
                        sb.append("""<c r="$ref" s="$styleId"><v>$numStr</v></c>""")
                    } else {
                        sb.append("""<c r="$ref" s="$styleId" t="inlineStr"><is><t>${safeInlineText(cellVal)}</t></is></c>""")
                    }
                }
            }
            sb.append("</row>")
            rowNum++
        }

        // 7. Total row
        if (data.totalRow != null) {
            sb.append("""<row r="$rowNum" ht="22" customHeight="1">""")
            for (cIdx in 0 until data.headers.size) {
                val cellVal = if (cIdx < data.totalRow.size) data.totalRow[cIdx] else ""
                val ref = "${colLetter(cIdx)}$rowNum"
                val numStr = parsePureNumber(cellVal)
                val styleId = if (cIdx <= 1 || numStr == null) 8 else 9

                if (numStr != null && cIdx > 1) {
                    sb.append("""<c r="$ref" s="$styleId"><v>$numStr</v></c>""")
                } else {
                    sb.append("""<c r="$ref" s="$styleId" t="inlineStr"><is><t>${safeInlineText(cellVal)}</t></is></c>""")
                }
            }
            sb.append("</row>")
            rowNum++
        }

        // 7b. Extra footer rows (e.g. Price & Amount rows on Form 8)
        for (extraRow in data.extraFooterRows) {
            sb.append("""<row r="$rowNum" ht="20" customHeight="1">""")
            for (cIdx in 0 until data.headers.size) {
                val cellVal = if (cIdx < extraRow.size) extraRow[cIdx] else ""
                val ref = "${colLetter(cIdx)}$rowNum"
                val styleId = if (cIdx <= 1) 8 else 6
                sb.append("""<c r="$ref" s="$styleId" t="inlineStr"><is><t>${safeInlineText(cellVal)}</t></is></c>""")
            }
            sb.append("</row>")
            rowNum++
        }

        // 8. Signatures
        if (data.signers.isNotEmpty()) {
            rowNum++
            sb.append("""<row r="$rowNum" ht="18" customHeight="1">""")
            sb.append("""<c r="A$rowNum" s="12" t="inlineStr"><is><t>Подписи должностных лиц:</t></is></c>""")
            sb.append("</row>")
            rowNum++

            for (s in data.signers) {
                sb.append("""<row r="$rowNum" ht="20" customHeight="1">""")
                sb.append("""<c r="A$rowNum" s="10" t="inlineStr"><is><t>${safeInlineText(s.first)}</t></is></c>""")
                sb.append("""<c r="B$rowNum" s="13" t="inlineStr"><is><t>${safeInlineText(s.second.ifBlank { "________" })}</t></is></c>""")
                val thirdCol = if (colCount >= 3) colLetter(2) else "C"
                sb.append("""<c r="$thirdCol$rowNum" s="11" t="inlineStr"><is><t>${safeInlineText(s.third)}</t></is></c>""")
                sb.append("</row>")
                rowNum++
            }
        }

        sb.append("</sheetData>")

        if (merges.isNotEmpty()) {
            sb.append("""<mergeCells count="${merges.size}">""")
            merges.forEach { ref -> sb.append("""<mergeCell ref="$ref"/>""") }
            sb.append("</mergeCells>")
        }

        sb.append("""<pageSetup orientation="landscape" paperSize="9" fitToWidth="1" fitToHeight="0"/>""")
        sb.append("</worksheet>")
        return sb.toString()
    }

    /**
     * Сохраняет файл в папку «Загрузки» устройства (Downloads) и возвращает File.
     */
    fun saveXlsxToDownloads(context: Context, fileName: String, bytes: ByteArray): File? {
        var downloadsUri: Uri? = null
        var cachedFile: File? = null
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Склад PRO")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw java.io.IOException("Не удалось создать файл в Загрузках")
                downloadsUri = uri
                val output = resolver.openOutputStream(uri)
                    ?: throw java.io.IOException("Не удалось записать файл в Загрузки")
                output.use { os ->
                    os.write(bytes)
                    os.flush()
                }
            } else {
                // Android 7-9: also save a durable copy in app-scoped Downloads without requiring legacy storage permission
                val extDownloads = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                if (extDownloads != null) {
                    val appFolder = File(extDownloads, "Склад PRO").apply { mkdirs() }
                    FileOutputStream(File(appFolder, fileName)).use { fos ->
                        fos.write(bytes)
                        fos.flush()
                    }
                }
            }

            val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
            val localFile = File(exportDir, fileName)
            cachedFile = localFile
            FileOutputStream(localFile).use { fos ->
                fos.write(bytes)
                fos.flush()
            }
            downloadsUri?.let { uri ->
                val completed = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                if (context.contentResolver.update(uri, completed, null, null) == 0) {
                    throw java.io.IOException("Не удалось завершить сохранение в Загрузки")
                }
            }

            Toast.makeText(context, "Файл сохранен: $fileName", Toast.LENGTH_LONG).show()
            return localFile
        } catch (e: Exception) {
            downloadsUri?.let { uri -> runCatching { context.contentResolver.delete(uri, null, null) } }
            cachedFile?.delete()
            e.printStackTrace()
            Toast.makeText(context, "Ошибка сохранения: ${e.message}", Toast.LENGTH_LONG).show()
            return null
        }
    }

    /**
     * Открывает диалог "Поделиться / Открыть в Excel" через системный шлюз Android
     */
    fun shareOrOpenExcel(context: Context, file: File?, fileName: String): Boolean {
        if (file == null || !file.exists()) {
            Toast.makeText(context, "Не удалось подготовить файл для отправки", Toast.LENGTH_SHORT).show()
            return false
        }

        try {
            val contentUri: Uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )

            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                putExtra(Intent.EXTRA_STREAM, contentUri)
                putExtra(Intent.EXTRA_SUBJECT, fileName)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }

            val chooser = Intent.createChooser(shareIntent, "Открыть или отправить ведомость Excel")
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
            return true
        } catch (e: Exception) {
            e.printStackTrace()
            Toast.makeText(context, "Не удалось открыть Excel: ${e.message}", Toast.LENGTH_LONG).show()
            return false
        }
    }
}
