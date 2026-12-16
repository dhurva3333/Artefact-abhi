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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.res.stringResource
import com.chethan616.clearpdf.R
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
    val objectRef: String? = null,
    val subtype: String? = null,
    val colorSpace: String? = null,
    val bitsPerComponent: Int? = null,
    val filters: String? = null,
    val hasMask: Boolean = false,
    val hasSoftMask: Boolean = false,
    val interpolate: Boolean = false,
    val placementMatrix: FloatArray? = null,
)

/** One painted vector path grouped at its PDF painting operator. */
data class InspectorVectorPath(
    val page: Int,
    val number: Int,
    val rect: FloatArray,
    val segmentCount: Int,
    val commands: List<String>,
    val commandsTruncated: Boolean,
    val paintOperator: String,
    val fillRule: String?,
    val strokeColor: String?,
    val fillColor: String?,
    val lineWidth: Float?,
    val lineCap: Int?,
    val lineJoin: Int?,
    val dashPattern: String?,
    val formDepth: Int,
    val formPath: List<String> = emptyList(),
)

/** A read-only PDF content-stream operator diagnostic. */
data class InspectorOperator(
    val page: Int,
    val number: Int,
    val stream: Int,
    val start: Long,
    val end: Long,
    val name: String,
    val operandCount: Int,
    val operands: String,
)

/** A unified, top-to-bottom row in the page inspector's current inventory. */
private sealed class InspectorItem(val key: String, val top: Float) {
    data class TextBlock(val paragraph: Paragraph, val generation: Long) :
        InspectorItem("g$generation-text-${paragraph.page}-${paragraph.number}", paragraph.box[1])

    data class Artwork(val image: InspectorImage, val generation: Long) :
        InspectorItem("g$generation-image-${image.page}-${image.objectRef ?: "direct"}-${image.number}", image.rect[1])

    data class Vector(val path: InspectorVectorPath, val generation: Long) :
        InspectorItem("g$generation-vector-${path.page}-${path.number}", path.rect[1])
}

/** The current read-only inspector selection, in displayed page points (top-left origin). */
data class InspectorSelection(
    val page: Int,
    val kind: String,
    val number: Int,
    val rect: FloatArray,
    /** Stable only for this document generation; edits invalidate the whole page inventory. */
    val objectId: String = "$page:$kind:$number",
)

/**
 * Read-only page inventory in Artefact's existing glass sheet. Text paragraphs and placed images
 * reuse the engine's existing inventories; vector rows group painted paths whose curves are flattened for bounds, not
 * independently editable PDF objects. Content operators are shown separately as diagnostics.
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

    val paragraphs = doc.paragraphs[page].orEmpty().filter { it.box.isValidInspectorRect() }
    val images = doc.inspectorImages[page].orEmpty().filter { it.rect.isValidInspectorRect() }
    val vectors = doc.inspectorPaths[page].orEmpty().filter { it.rect.isValidInspectorRect() }
    val operators = doc.inspectorOperators[page].orEmpty()
    val editableObjects = doc.inspectorObjects[page]?.objects.orEmpty()
    val generation = doc.info.generation.toLong()
    val entries = buildList<InspectorItem> {
        paragraphs.forEach { add(InspectorItem.TextBlock(it, generation)) }
        images.forEach { add(InspectorItem.Artwork(it, generation)) }
        vectors.forEach { add(InspectorItem.Vector(it, generation)) }
    }.sortedWith(compareBy<InspectorItem> { it.top }.thenBy { it.key })
    val selected = doc.inspectorSelection

    // Preserve the live text selection when Inspect Page is opened. The page inventory is
    // paragraph-based, but the reader already exposes an exact glyph range and per-line boxes.
    // Show that selection independently instead of silently promoting it to the whole paragraph.
    val textSelection = doc.selection.selection?.takeIf {
        it.range.page.toInt() == page && it.range.end > it.range.start
    }
    var selectedText by remember(doc) { mutableStateOf("") }
    LaunchedEffect(doc, textSelection?.range) {
        selectedText = if (textSelection == null) "" else {
            runCatching { doc.selection.text().orEmpty() }.getOrDefault("")
        }
    }
    val selectedTextRect = textSelection?.rects
        ?.takeIf { rects -> rects.isNotEmpty() && rects.all { rect -> rect.size >= 4 && rect.take(4).all { it.isFinite() } } }
        ?.let { rects ->
            floatArrayOf(
                rects.minOf { it[0] },
                rects.minOf { it[1] },
                rects.maxOf { it[2] },
                rects.maxOf { it[3] },
            )
        }

    PdfSheet(onDismiss = { ctl.sheet = ViewerSheet.None }, maxHeightFraction = 0.88f) {
        SheetBackHeader(stringResource(R.string.inspector_title), onBack = { ctl.sheet = ViewerSheet.None })
        Text(
            stringResource(R.string.inspector_page_count, page + 1, doc.pageCount, entries.size),
            style = ClearType.Caption,
            color = clear.inkSoft,
            modifier = Modifier.padding(start = 22.dp, end = 22.dp, bottom = 8.dp),
        )
        if (doc.isOffice) {
            Text(stringResource(R.string.inspector_pdf_only), color = clear.inkSoft, modifier = Modifier.padding(22.dp))
        } else if (!loaded) {
            Text(stringResource(R.string.inspector_loading), color = clear.inkSoft, modifier = Modifier.padding(22.dp))
        } else {
            doc.inspectorErrors[page]?.let { error ->
                Text(
                    stringResource(R.string.inspector_partial_error, error),
                    style = ClearType.Caption,
                    color = Candy.Sky,
                    modifier = Modifier.padding(horizontal = 22.dp, vertical = 8.dp),
                )
            }
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 560.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (textSelection != null && selectedText.isNotBlank() && selectedTextRect != null) {
                    item(key = "selected-text-${generation}-${textSelection.range.start}-${textSelection.range.end}") {
                        InspectorSectionLabel("Selected text")
                        val range = textSelection.range
                        val objectId = "${doc.id}:${generation}:${page}:text-selection:${range.start}:${range.end}"
                        InspectorRow(
                            icon = LucideIcons.FileText,
                            title = selectedText.replace('\n', ' '),
                            detail = "Selected glyphs ${range.start + 1u}–${range.end} · " +
                                stringResource(
                                    R.string.inspector_position,
                                    selectedTextRect[0],
                                    selectedTextRect[1],
                                    selectedTextRect[2] - selectedTextRect[0],
                                    selectedTextRect[3] - selectedTextRect[1],
                                ),
                            selected = selected?.objectId == objectId,
                            onClick = {
                                doc.inspectorSelection = InspectorSelection(
                                    page, "text-selection", range.start.toInt(),
                                    selectedTextRect.copyOf(), objectId,
                                )
                                doc.viewer.goToPage(page, (selectedTextRect[1] - 72f).coerceAtLeast(0f))
                                ctl.sheet = ViewerSheet.None
                            },
                        )
                    }
                }
                if (editableObjects.isNotEmpty()) {
                    item(key = "editable-object-tree-$generation") {
                        InspectorSectionLabel("Editable object tree")
                    }
                    items(editableObjects, key = { "editable-$generation-${it.kind}-${it.index}" }) { obj ->
                        val objectId = "${doc.id}:$generation:$page:editable:${obj.kind}:${obj.index}"
                        val rect = obj.rect
                        val objectGeneration = doc.inspectorObjects[page]?.generation ?: generation
                        val position = stringResource(
                            R.string.inspector_position,
                            rect[0], rect[1], rect[2] - rect[0], rect[3] - rect[1],
                        )
                        Column {
                            InspectorRow(
                                icon = when (obj.kind) {
                                    "text" -> LucideIcons.FileText
                                    "image" -> LucideIcons.Images
                                    else -> LucideIcons.Shapes
                                },
                                title = obj.text?.replace('\n', ' ')?.takeIf { it.isNotBlank() }
                                    ?: "${obj.type.replaceFirstChar { it.uppercase() }} · ${obj.kind} #${obj.index}",
                                detail = "${obj.kind} reference #${obj.index} · $position",
                                selected = selected?.objectId == objectId,
                                onClick = {
                                    doc.inspectorSelection = InspectorSelection(
                                        page, "editable-object", obj.index, rect.copyOf(), objectId,
                                    )
                                },
                            )
                            if (selected?.objectId == objectId) {
                                Text(
                                    "Move selected object · 10 pt",
                                    style = ClearType.Caption,
                                    color = clear.inkSoft,
                                    modifier = Modifier.padding(start = 56.dp, top = 2.dp),
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(start = 48.dp, end = 8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    TextButton(onClick = {
                                        vm.runTool(doc, "object_move", mapOf(
                                            "page" to page + 1,
                                            "objects" to listOf(mapOf("kind" to obj.kind, "index" to obj.index)),
                                            "offset" to listOf(-10.0, 0.0),
                                            "generation" to objectGeneration,
                                        ))
                                    }) { Text("← 10") }
                                    TextButton(onClick = {
                                        vm.runTool(doc, "object_move", mapOf(
                                            "page" to page + 1,
                                            "objects" to listOf(mapOf("kind" to obj.kind, "index" to obj.index)),
                                            "offset" to listOf(10.0, 0.0),
                                            "generation" to objectGeneration,
                                        ))
                                    }) { Text("→ 10") }
                                    TextButton(onClick = {
                                        vm.runTool(doc, "object_move", mapOf(
                                            "page" to page + 1,
                                            "objects" to listOf(mapOf("kind" to obj.kind, "index" to obj.index)),
                                            "offset" to listOf(0.0, -10.0),
                                            "generation" to objectGeneration,
                                        ))
                                    }) { Text("↑ 10") }
                                    TextButton(onClick = {
                                        vm.runTool(doc, "object_move", mapOf(
                                            "page" to page + 1,
                                            "objects" to listOf(mapOf("kind" to obj.kind, "index" to obj.index)),
                                            "offset" to listOf(0.0, 10.0),
                                            "generation" to objectGeneration,
                                        ))
                                    }) { Text("↓ 10") }
                                }
                            }
                        }
                    }
                }
                if (entries.isNotEmpty()) {
                    item { InspectorSectionLabel(stringResource(R.string.inspector_objects_section)) }
                    itemsIndexed(entries, key = { _, entry -> entry.key }) { index, entry ->
                        val previous = entries.getOrNull(index - 1)
                        val startsSection = when (entry) {
                            is InspectorItem.TextBlock -> previous !is InspectorItem.TextBlock
                            is InspectorItem.Artwork -> previous !is InspectorItem.Artwork
                            is InspectorItem.Vector -> previous !is InspectorItem.Vector
                        }
                        if (startsSection) {
                            val label = when (entry) {
                                is InspectorItem.TextBlock -> stringResource(R.string.inspector_text_section)
                                is InspectorItem.Artwork -> stringResource(R.string.inspector_images_section)
                                is InspectorItem.Vector -> stringResource(R.string.inspector_vector_paths_section)
                            }
                            InspectorSectionLabel(label)
                        }
                        when (entry) {
                            is InspectorItem.TextBlock -> {
                                val paragraph = entry.paragraph
                                val objectId = "${doc.id}:$generation:$page:text:${paragraph.number}"
                                val isSelected = selected?.objectId == objectId
                                val paragraphText = paragraph.text.replace('\n', ' ')
                                val paragraphTitle = if (paragraphText.isBlank()) {
                                    stringResource(R.string.inspector_text_block, paragraph.number)
                                } else {
                                    paragraphText
                                }
                                val fontDetail = stringResource(R.string.inspector_font_size, paragraph.font, paragraph.size.toInt())
                                val positionDetail = stringResource(R.string.inspector_position, paragraph.box[0], paragraph.box[1], paragraph.box[2] - paragraph.box[0], paragraph.box[3] - paragraph.box[1])
                                val colorDetail = if (paragraph.color != null) stringResource(R.string.inspector_text_color, paragraph.color) else null
                                val runDetails = paragraph.runs.mapNotNull { run ->
                                    val start = run.start.coerceIn(0, paragraph.text.length)
                                    val end = run.end.coerceIn(start, paragraph.text.length)
                                    if (end <= start) return@mapNotNull null
                                    val runText = paragraph.text.substring(start, end).replace('\n', ' ')
                                    val style = when {
                                        run.bold && run.italic -> "Bold + italic"
                                        run.bold -> "Bold"
                                        run.italic -> "Italic"
                                        else -> "Regular"
                                    }
                                    "Run ${start + 1}–${end}: \"$runText\" ($style)"
                                }
                                val paragraphDetail = listOf(fontDetail, positionDetail, colorDetail)
                                    .filterNotNull()
                                    .plus(runDetails)
                                    .joinToString(" · ")
                                InspectorRow(
                                    icon = LucideIcons.FileText,
                                    title = paragraphTitle,
                                    detail = paragraphDetail,
                                    selected = isSelected,
                                    onClick = {
                                        doc.inspectorSelection = InspectorSelection(page, "text", paragraph.number, paragraph.box.copyOf(), objectId)
                                        doc.viewer.goToPage(page, (paragraph.box[1] - 72f).coerceAtLeast(0f))
                                        ctl.sheet = ViewerSheet.None
                                    },
                                )

                                // Style runs are separate inspector entries, not merely appended
                                // to the paragraph summary. Their offsets are editor-character
                                // offsets (not PDF glyph indices), so keep them informational
                                // until the engine exposes a reliable character-to-glyph map.
                                paragraph.runs.forEachIndexed { runIndex, run ->
                                    val start = run.start.coerceIn(0, paragraph.text.length)
                                    val end = run.end.coerceIn(start, paragraph.text.length)
                                    if (end > start) {
                                        val runText = paragraph.text.substring(start, end).replace('\n', ' ')
                                        val style = when {
                                            run.bold && run.italic -> "Bold + italic"
                                            run.bold -> "Bold"
                                            run.italic -> "Italic"
                                            else -> "Regular"
                                        }
                                        InspectorRow(
                                            icon = LucideIcons.Type,
                                            title = runText.ifBlank { "Text run ${runIndex + 1}" },
                                            detail = "Run ${runIndex + 1} · Characters ${start + 1}–${end} · $style · ${paragraph.font} · ${paragraph.size} pt",
                                            selected = false,
                                            enabled = false,
                                            onClick = {},
                                        )
                                    }
                                }
                            }
                            is InspectorItem.Vector -> {
                                val path = entry.path
                                val objectId = "${doc.id}:$generation:$page:vector-path:${path.number}"
                                val isSelected = selected?.objectId == objectId
                                val detail = buildList {
                                    add("${path.paintOperator} · ${path.segmentCount} segments · ${path.commands.joinToString(" ")}${if (path.commandsTruncated) " …" else ""}")
                                    path.fillRule?.let { add("Fill rule $it") }
                                    path.strokeColor?.let { add("Stroke $it") }
                                    path.fillColor?.let { add("Fill $it") }
                                    path.lineWidth?.let { add("Line width $it user units") }
                                    path.lineCap?.let { cap ->
                                        val label = when (cap) { 0 -> "Butt"; 1 -> "Round"; 2 -> "Projecting square"; else -> "Unknown ($cap)" }
                                        add("Line cap $label")
                                    }
                                    path.lineJoin?.let { join ->
                                        val label = when (join) { 0 -> "Miter"; 1 -> "Round"; 2 -> "Bevel"; else -> "Unknown ($join)" }
                                        add("Line join $label")
                                    }
                                    path.dashPattern?.let { add("Dash $it") }
                                    if (path.formDepth > 0) add("Nested Form depth ${path.formDepth}")
                                    if (path.formPath.isNotEmpty()) add("Form ancestry ${path.formPath.joinToString(" → ") { "/$it" }}")
                                    add(stringResource(R.string.inspector_position, path.rect[0], path.rect[1], path.rect[2] - path.rect[0], path.rect[3] - path.rect[1]))
                                }.joinToString(" · ")
                                InspectorRow(
                                    icon = LucideIcons.Shapes,
                                    title = stringResource(R.string.inspector_vector_path, path.number),
                                    detail = detail,
                                    selected = isSelected,
                                    onClick = {
                                        doc.inspectorSelection = InspectorSelection(page, "vector-path", path.number, path.rect.copyOf(), objectId)
                                        doc.viewer.goToPage(page, (path.rect[1] - 72f).coerceAtLeast(0f))
                                        ctl.sheet = ViewerSheet.None
                                    },
                                )
                            }
                            is InspectorItem.Artwork -> {
                                val image = entry.image
                                val objectId = "${doc.id}:$generation:$page:${image.kind}:${image.objectRef ?: "direct"}:${image.number}"
                                val isSelected = selected?.objectId == objectId
                                val baseDetail = when {
                                    image.visibleRect == null -> stringResource(R.string.inspector_image_hidden)
                                    image.kind == "form" -> stringResource(R.string.inspector_form_artwork)
                                    image.pixelWidth > 0 && image.pixelHeight > 0 -> stringResource(R.string.inspector_pixel_dimensions, image.pixelWidth, image.pixelHeight)
                                    else -> stringResource(R.string.inspector_raster_image)
                                }
                                val metadataDetail = buildList {
                                    image.objectRef?.let { add("Object $it") }
                                    image.subtype?.let { add("Subtype $it") }
                                    image.colorSpace?.let { add("Color space $it") }
                                    image.bitsPerComponent?.let { add("$it bits/component") }
                                    image.filters?.takeIf { it != "[]" }?.let { add("Filter $it") }
                                    if (image.hasMask) add("Mask")
                                    if (image.hasSoftMask) add("Soft mask")
                                    if (image.interpolate) add("Interpolated")
                                    image.placementMatrix?.let { matrix ->
                                        if (matrix.size == 6) add("PDF placement matrix [${matrix.joinToString(", ") { v -> "%.2f".format(v) }}]")
                                    }
                                }
                                val detail = (listOf(baseDetail) + metadataDetail).joinToString(" · ")
                                val imageKind = image.kind.replaceFirstChar { it.uppercase() }
                                val imageTitle = if (image.resourceName != null) {
                                    stringResource(R.string.inspector_named_image, imageKind, image.resourceName)
                                } else {
                                    stringResource(R.string.inspector_numbered_image, imageKind, image.number)
                                }
                                val rect = image.visibleRect?.takeIf { it.isValidInspectorRect() } ?: image.rect
                                val imagePosition = stringResource(R.string.inspector_position, rect[0], rect[1], rect[2] - rect[0], rect[3] - rect[1])
                                InspectorRow(
                                    icon = LucideIcons.Images,
                                    title = imageTitle,
                                    detail = "$detail · $imagePosition",
                                    selected = isSelected,
                                    enabled = image.visibleRect != null,
                                    onClick = {
                                        val selectedRect = image.visibleRect ?: image.rect
                                        doc.inspectorSelection = InspectorSelection(page, image.kind, image.number, selectedRect.copyOf(), objectId)
                                        doc.viewer.goToPage(page, (selectedRect[1] - 72f).coerceAtLeast(0f))
                                        ctl.sheet = ViewerSheet.None
                                    },
                                )
                            }
                        }
                    }
                }
                if (operators.isNotEmpty()) {
                    item { InspectorSectionLabel(stringResource(R.string.inspector_operator_section)) }
                    items(operators, key = { "operator-$generation-${it.page}-${it.stream}-${it.number}" }) { op ->
                        InspectorRow(
                            icon = LucideIcons.CodeXml,
                            title = stringResource(R.string.inspector_operator_title, op.name, op.stream, op.number),
                            detail = stringResource(R.string.inspector_operator_details, op.start, op.end, op.operandCount, op.operands),
                            selected = false,
                            enabled = false,
                            onClick = {},
                        )
                    }
                }
                if (entries.isEmpty() && operators.isEmpty() && doc.inspectorErrors[page] == null) {
                    item {
                        Text(
                            stringResource(R.string.inspector_empty),
                            style = ClearType.Body,
                            color = clear.inkSoft,
                            modifier = Modifier.padding(horizontal = 22.dp, vertical = 18.dp),
                        )
                    }
                }
                item {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.inspector_v1_scope),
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

private fun FloatArray.isValidInspectorRect(): Boolean =
    size >= 4 && take(4).all { it.isFinite() } && this[2] > this[0] && this[3] > this[1]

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
                maxLines = 3,
            )
        }
        if (selected) Text(stringResource(R.string.inspector_selected), style = ClearType.Caption, color = Candy.Sky)
    }
}
