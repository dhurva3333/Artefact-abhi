package com.chethan616.clearpdf.ui.viewer

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chethan616.clearpdf.ui.AppViewModel
import com.chethan616.clearpdf.ui.LucideIcons
import com.chethan616.clearpdf.ui.OpenDocument
import com.chethan616.clearpdf.ui.PdfSheet
import com.chethan616.clearpdf.ui.SheetBackHeader
import com.chethan616.clearpdf.ui.theme.Candy
import com.chethan616.clearpdf.ui.theme.ClearType
import com.chethan616.clearpdf.ui.theme.clear

/** A raster image or grouped Form XObject reported by the engine's page_images inventory. */
data class InspectorImage(
    val page: Int,
    val number: Int,
    val rect: FloatArray,
    /** Null means the image is fully clipped/hidden on this page. */
    val visibleRect: FloatArray?,
    val kind: String,
    val pixelWidth: Int,
    val pixelHeight: Int,
    val resourceName: String?,
)

/** The current read-only inspector selection, in displayed page points (top-left origin). */
data class InspectorSelection(
    val page: Int,
    val kind: String,
    val number: Int,
    val rect: FloatArray,
)

/**
 * Read-only first pass of the inspector, presented in Artefact's existing glass sheet. It reuses
 * the app's paragraph inventory and the Rust engine's page_images inventory. It deliberately
 * does not claim to enumerate vector paths or raw content operators yet.
 */
@Composable
fun InspectorSheet(vm: AppViewModel, doc: OpenDocument) {
    val ctl = doc.controller
    val page = doc.viewer.currentPage.coerceIn(0, (doc.pageCount - 1).coerceAtLeast(0))
    var loaded by remember(doc, page, doc.info.generation) { mutableStateOf(false) }
    LaunchedEffect(doc, page, doc.info.generation) {
        vm.loadInspectorPage(doc, page)
        loaded = true
    }

    val paragraphs = doc.paragraphs[page].orEmpty()
    val images = doc.inspectorImages[page].orEmpty()
    val selected = doc.inspectorSelection

    PdfSheet(onDismiss = { ctl.sheet = ViewerSheet.None }, maxHeightFraction = 0.88f) {
        SheetBackHeader("Page inspector", onBack = { ctl.sheet = ViewerSheet.None })
        Text(
            "Page ${page + 1} of ${doc.pageCount} · ${paragraphs.size + images.size} elements",
            style = ClearType.Caption,
            color = clear.inkSoft,
            modifier = Modifier.padding(start = 22.dp, end = 22.dp, bottom = 8.dp),
        )
        if (doc.isOffice) {
            Text("The PDF inspector is available for PDF documents.", color = clear.inkSoft, modifier = Modifier.padding(22.dp))
        } else if (!loaded) {
            Text("Reading page elements…", color = clear.inkSoft, modifier = Modifier.padding(22.dp))
        } else {
            doc.inspectorErrors[page]?.let { error ->
                Text(
                    "Some page elements could not be inspected. $error",
                    style = ClearType.Caption,
                    color = Candy.Sky,
                    modifier = Modifier.padding(horizontal = 22.dp, vertical = 8.dp),
                )
            }
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 560.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (paragraphs.isNotEmpty()) {
                    item { InspectorSectionLabel("TEXT") }
                    items(paragraphs, key = { "text-${it.page}-${it.number}" }) { paragraph ->
                        val isSelected = selected?.page == page && selected.kind == "text" && selected.number == paragraph.number
                        InspectorRow(
                            icon = LucideIcons.FileText,
                            title = paragraph.text.replace('\n', ' ').ifBlank { "Text block ${paragraph.number}" },
                            detail = "${paragraph.font} · ${paragraph.size.toInt()} pt",
                            selected = isSelected,
                            onClick = {
                                doc.inspectorSelection = InspectorSelection(page, "text", paragraph.number, paragraph.box.copyOf())
                                doc.viewer.goToPage(page, (paragraph.box[1] - 72f).coerceAtLeast(0f))
                                ctl.sheet = ViewerSheet.None
                            },
                        )
                    }
                }
                if (images.isNotEmpty()) {
                    item { InspectorSectionLabel("IMAGES & FORM ARTWORK") }
                    items(images, key = { "image-${it.page}-${it.number}" }) { image ->
                        val isSelected = selected?.page == page && selected.kind == image.kind && selected.number == image.number
                        val detail = when {
                            image.visibleRect == null -> "Not visible · clipped by page content"
                            image.kind == "form" -> "Form artwork · grouped PDF object"
                            image.pixelWidth > 0 && image.pixelHeight > 0 -> "${image.pixelWidth} × ${image.pixelHeight} px"
                            else -> "Raster image"
                        }
                        InspectorRow(
                            icon = LucideIcons.Images,
                            title = image.resourceName?.let { "${image.kind.replaceFirstChar { it.uppercase() }} · $it" }
                                ?: "${image.kind.replaceFirstChar { it.uppercase() }} #${image.number}",
                            detail = detail,
                            selected = isSelected,
                            enabled = image.visibleRect != null,
                            onClick = {
                                val rect = image.visibleRect ?: image.rect
                                doc.inspectorSelection = InspectorSelection(page, image.kind, image.number, rect.copyOf())
                                doc.viewer.goToPage(page, (rect[1] - 72f).coerceAtLeast(0f))
                                ctl.sheet = ViewerSheet.None
                            },
                        )
                    }
                }
                if (paragraphs.isEmpty() && images.isEmpty() && doc.inspectorErrors[page] == null) {
                    item {
                        Text(
                            "No text or image objects were found on this page.",
                            style = ClearType.Body,
                            color = clear.inkSoft,
                            modifier = Modifier.padding(horizontal = 22.dp, vertical = 18.dp),
                        )
                    }
                }
                item {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "V1 shows text, raster images and grouped Form artwork. Vector paths and raw PDF operators are not exposed here yet.",
                        style = ClearType.Caption,
                        color = clear.inkSoft,
                        modifier = Modifier.padding(horizontal = 22.dp, vertical = 10.dp),
                    )
                    Spacer(Modifier.height(12.dp))
                }
            }
        }
    }
}

@Composable
private fun InspectorSectionLabel(label: String) {
    Text(
        label,
        style = ClearType.Label.copy(fontSize = 11.sp),
        color = clear.inkFaint,
        modifier = Modifier.padding(start = 22.dp, top = 12.dp, bottom = 4.dp),
    )
}

@Composable
private fun InspectorRow(
    icon: ImageVector,
    title: String,
    detail: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 2.dp)
            .clip(RoundedCornerShape(16.dp))
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier)
            .background(if (selected) Candy.Sky.copy(alpha = 0.13f) else Color.Transparent)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, null, tint = if (enabled) Candy.Sky else clear.inkFaint)
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = ClearType.Body,
                color = if (enabled) clear.ink else clear.inkFaint,
                maxLines = 2,
            )
            Text(
                detail,
                style = ClearType.Caption,
                color = clear.inkSoft,
                maxLines = 1,
            )
        }
        if (selected) Text("Selected", style = ClearType.Caption, color = Candy.Sky)
    }
}
