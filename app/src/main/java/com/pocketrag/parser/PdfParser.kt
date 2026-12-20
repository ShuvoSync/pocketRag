package com.pocketrag.parser

import android.content.Context
import android.net.Uri
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper

data class ParsedChunk(
    val docName: String,
    val source: String,
    val text: String
)

class PdfParser(private val context: Context) {
    fun parse(uri: Uri, docName: String): List<ParsedChunk> {
        PDFBoxResourceLoader.init(context.applicationContext)
        context.contentResolver.openInputStream(uri)?.use { stream ->
            PDDocument.load(stream).use { doc ->
                val stripper = PDFTextStripper()
                val chunks = mutableListOf<ParsedChunk>()
                for (page in 1..doc.numberOfPages) {
                    stripper.startPage = page
                    stripper.endPage = page
                    val text = stripper.getText(doc).trim()
                    if (text.isNotEmpty()) {
                        chunks += ParsedChunk(docName, "Page $page", text.take(1200))
                    }
                }
                return chunks
            }
        }
        return emptyList()
    }
}
