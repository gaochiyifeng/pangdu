package cn.pocket.assistant.attachments

import android.content.Context
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipInputStream

/**
 * T70-05: Extracts readable text from Word (.docx) and PDF (.pdf) attachments locally.
 * - .docx: Unzips word/document.xml and extracts paragraph text (<w:t> and <w:p>).
 * - .pdf: Extracts readable text streams and verifies page count via Android PdfRenderer (max 30 pages or 50,000 chars).
 */
object DocumentTextExtractor {
    const val MAX_PAGES = 30
    const val MAX_CHARS = 50_000

    fun extractDocxText(docxBytes: ByteArray, maxChars: Int = MAX_CHARS): String {
        var xmlText = ""
        ZipInputStream(ByteArrayInputStream(docxBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.name == "word/document.xml") {
                    xmlText = zis.readBytes().toString(Charsets.UTF_8)
                    break
                }
            }
        }
        require(xmlText.isNotBlank()) { "Word (.docx) 文件中未找到 word/document.xml 正文。" }
        return parseWordDocumentXml(xmlText, maxChars)
    }

    fun parseWordDocumentXml(xml: String, maxChars: Int = MAX_CHARS): String {
        val sb = StringBuilder()
        val pRegex = Regex("""<w:p\b[^>]*>(.*?)</w:p>""", RegexOption.DOT_MATCHES_ALL)
        val tRegex = Regex("""<w:t(?:\s[^>]*)?>(.*?)</w:t>""", RegexOption.DOT_MATCHES_ALL)
        val paragraphs = pRegex.findAll(xml).toList()
        if (paragraphs.isNotEmpty()) {
            for (pMatch in paragraphs) {
                val pBody = pMatch.groupValues[1]
                val line = tRegex.findAll(pBody).joinToString("") { decodeXmlEntities(it.groupValues[1]) }.trim()
                if (line.isNotEmpty()) {
                    if (sb.isNotEmpty()) sb.append('\n')
                    sb.append(line)
                    if (sb.length >= maxChars) break
                }
            }
        } else {
            val allText = tRegex.findAll(xml).joinToString(" ") { decodeXmlEntities(it.groupValues[1]) }.trim()
            sb.append(allText)
        }
        val result = sb.toString().take(maxChars).trim()
        require(result.isNotBlank()) { "Word 文档中没有可提取的文字内容。" }
        return result
    }

    fun extractPdfText(context: Context?, pdfBytes: ByteArray, maxPages: Int = MAX_PAGES, maxChars: Int = MAX_CHARS): String {
        require(pdfBytes.size >= 5 && String(pdfBytes, 0, 5, Charsets.US_ASCII) == "%PDF-") {
            "不是有效的 PDF 文件。"
        }
        var pageCount = 0
        if (context != null) {
            val tmp = File.createTempFile("pangdu_pdf_", ".pdf", context.cacheDir)
            try {
                tmp.writeBytes(pdfBytes)
                ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY)?.use { pfd ->
                    PdfRenderer(pfd).use { renderer ->
                        pageCount = renderer.pageCount
                    }
                }
                require(pageCount>0)
            } catch (e: Exception) {
                throw IllegalArgumentException("无法打开 PDF，请检查文件是否损坏或加密。",e)
            } finally {
                tmp.delete()
            }
        }
        val rawStr = String(pdfBytes, Charsets.ISO_8859_1)
        val literalRegex = Regex("""\(([^()\\]*(?:\\.[^()\\]*)*)\)\s*Tj""")
        val tjArrayRegex = Regex("""\[(.*?)\]\s*TJ""", RegexOption.DOT_MATCHES_ALL)
        val innerParen = Regex("""\(([^()\\]*(?:\\.[^()\\]*)*)\)""")

        val extracted = StringBuilder()
        if (pageCount > 0) {
            extracted.append("[PDF 文档 · 共 ${minOf(pageCount, maxPages)}/${pageCount} 页]\n")
        }
        val headerLength=extracted.length
        for (m in literalRegex.findAll(rawStr)) {
            val chunk = unescapePdfString(m.groupValues[1]).trim()
            if (chunk.isNotEmpty()) {
                extracted.append(chunk).append(' ')
                if (extracted.length >= maxChars) break
            }
        }
        if (extracted.length < maxChars) {
            for (m in tjArrayRegex.findAll(rawStr)) {
                val arrBody = m.groupValues[1]
                val line = innerParen.findAll(arrBody).joinToString("") { unescapePdfString(it.groupValues[1]) }.trim()
                if (line.isNotEmpty()) {
                    extracted.append(line).append('\n')
                    if (extracted.length >= maxChars) break
                }
            }
        }
        require(extracted.length>headerLength) { "未提取到 PDF 正文，请改用可复制文字的文件或上传页面图片。" }
        return extracted.toString().take(maxChars).trim()
    }

    private fun unescapePdfString(s: String): String =
        s.replace("\\n", "\n")
            .replace("\\r", "\r")
            .replace("\\t", "\t")
            .replace("\\(", "(")
            .replace("\\)", ")")
            .replace("\\\\", "\\")

    private fun decodeXmlEntities(s: String): String =
        s.replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&amp;", "&")
}
