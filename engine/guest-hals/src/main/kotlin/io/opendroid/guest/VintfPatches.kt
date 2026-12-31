package io.opendroid.guest

private val replacedHals = guestHals.mapTo(mutableSetOf()) { it.name }
private val legacyOptionalHals = setOf("android.hardware.drm", "android.hardware.media.omx")

// Edit only complete HAL blocks. A full XML reserialization would also change vendor
// comments, whitespace and attribute order on every boot.
private val halBlocks = Regex(
    """(?s)<!--.*?-->|<hal(?=[\s>])([^>]*?)(?<!/)>(.*?)</hal\s*>""",
)
private val comments = Regex("""(?s)<!--.*?-->""")
private val halName = Regex("""<name>\s*([^<\s]+)\s*</name>""")
private val format = Regex("""\sformat\s*=\s*["']([^"']+)["']""")
private val required = Regex("""(\soptional\s*=\s*["'])false(["'])""")

internal fun String.withoutReplacedHidlHals(): String =
    editHidlBlocks(replacedHals, includeImplicitHidl = true) { "" }

internal fun String.withOptionalLegacyHidlHals(): String =
    editHidlBlocks(legacyOptionalHals, includeImplicitHidl = false) { block ->
        val startTag = block.substringBefore('>')
        required.replaceFirst(startTag, "$1true$2") + block.substring(startTag.length)
    }

private fun String.editHidlBlocks(
    names: Set<String>,
    includeImplicitHidl: Boolean,
    edit: (String) -> String,
): String = halBlocks.replace(this) { match ->
    val attributes = match.groups[1]?.value ?: return@replace match.value
    val declared = format.find(attributes)?.groupValues?.get(1)
    if (declared != "hidl" && !(declared == null && includeImplicitHidl)) return@replace match.value
    val body = match.groupValues[2].replace(comments, "")
    if (halName.find(body)?.groupValues?.get(1) in names) edit(match.value) else match.value
}
