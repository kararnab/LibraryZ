package com.libraryz.data

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Image
import platform.CoreGraphics.CGSizeMake
import platform.PDFKit.PDFDocument
import platform.PDFKit.kPDFDisplayBoxMediaBox
import platform.UIKit.UIImagePNGRepresentation

// Compiles on Linux (Kotlin >= 2.4 builds iOS klibs off-Mac) but has never
// run — linking and on-device checks still need a Mac.
//
// Mirrors the Android (PdfRenderer) and Desktop (PDFBox) actuals: render a page
// to a platform image, PNG-encode it, then go bytes -> Skia Image -> Compose
// ImageBitmap (the same final hop the Desktop/Wasm backends use).
actual val isPdfPreviewSupported: Boolean = true

@OptIn(ExperimentalForeignApi::class)
actual suspend fun openPdfReader(bytes: ByteArray): PagedReader =
    withContext(Dispatchers.Default) {
        // Kotlin/Native declares the constructor non-null; when PDFKit's initWithData:
        // answers nil (bytes that aren't a PDF) the call fails instead of returning null.
        val doc = runCatching { PDFDocument(data = bytes.toNSData()) }.getOrElse { error("could not parse PDF") }
        IosPdfReader(doc)
    }

@OptIn(ExperimentalForeignApi::class)
private class IosPdfReader(private val doc: PDFDocument) : PagedReader {

    override val pageCount: Int get() = doc.pageCount.toInt()

    override suspend fun renderPage(pageIndex: Int, widthPx: Int): ImageBitmap =
        withContext(Dispatchers.Default) {
            val page = doc.pageAtIndex(pageIndex.toULong())
                ?: error("no page at index $pageIndex")

            // Preserve the page aspect ratio: scale the media box to widthPx.
            val box = kPDFDisplayBoxMediaBox
            val (w, h) = page.boundsForBox(box).useContents { size.width to size.height }
            val scale = if (w > 0) widthPx / w else 1.0
            val targetSize = CGSizeMake(widthPx.toDouble(), h * scale)

            // thumbnailOfSize renders the page into a UIImage off the main thread.
            val image = page.thumbnailOfSize(targetSize, forBox = box)
            val png = UIImagePNGRepresentation(image)
                ?: error("failed to PNG-encode rendered page")
            Image.makeFromEncoded(png.toByteArray()).toComposeImageBitmap()
        }

    override suspend fun landscapePages(): Set<Int> = withContext(Dispatchers.Default) {
        (0 until pageCount).filterTo(HashSet()) { i ->
            val page = doc.pageAtIndex(i.toULong()) ?: return@filterTo false
            val (w, h) = page.boundsForBox(kPDFDisplayBoxMediaBox).useContents { size.width to size.height }
            if (page.rotation % 180 != 0L) h > w else w > h
        }
    }

    // PDFDocument has no explicit dispose; ARC reclaims it once unreferenced.
    override fun close() {}
}
