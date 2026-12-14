package paperknife.core.editing

import paperknife.core.content.ContentOp
import paperknife.core.content.ContentParser
import paperknife.core.pdfium.PdfiumNative.FPDF_PAGEOBJ_FORM
import paperknife.core.syntax.CosDict
import paperknife.core.syntax.CosName
import paperknife.core.syntax.CosNumber
import paperknife.core.syntax.CosObject
import paperknife.core.syntax.CosRef
import paperknife.core.syntax.CosStream
import paperknife.core.syntax.CosWriter
import paperknife.core.syntax.IncrementalUpdate
import paperknife.core.syntax.PdfFile
import paperknife.core.syntax.PdfPageNode
import paperknife.core.syntax.StreamFilters
import paperknife.core.syntax.StreamUpdate
import paperknife.core.syntax.ValueUpdate
import java.io.ByteArrayOutputStream

/** A page with the content of one of its form XObjects moved onto it, or why that can't be done. */
internal data class FormUnwrapResult(val candidate: ByteArray?, val problem: String?)

/**
 * Moves the content of a form XObject a page draws onto the page itself, so that the text in it
 * can be edited like the page's own text (see [paperknife.core.DocumentSession]). Some programs put
 * a whole page into one form XObject, for example when they print a PDF to a new PDF. The
 * operation that draws the form becomes the form's content, drawn as PDFium draws the form: in the
 * form's matrix, clipped to its bounding box, in a graphics state of its own. The form's resources
 * join the page's, renamed where the page already uses a name for something else. The page gets a
 * content stream and resources of its own, appended as an incremental update, so other pages and
 * the form itself stay as they were. The result must then look and read exactly as before.
 */
internal object FormUnwrap {
    const val UNREADABLE_MESSAGE =
        "PaperKnife can't read the block of content this text is part of (a form XObject) with certainty, so it can't edit this text."

    const val UNSUPPORTED_MESSAGE =
        "This text is part of a block of content (a form XObject) that PaperKnife can't take apart yet, because it uses transparency, layers, accessibility tags or content from another file, so it can't edit this text."

    const val ENCRYPTED_MESSAGE =
        "This text is part of a block of content (a form XObject), which PaperKnife can't take apart in encrypted PDFs yet, so it can't edit this text."

    const val NO_ROOM_MESSAGE =
        "This text is part of a block of content (a form XObject) that PaperKnife would have to take apart, and the PDF has too many objects for that."

    const val CHANGED_MESSAGE =
        "PaperKnife couldn't take apart the block of content this text is part of (a form XObject) without changing the page, so it can't edit this text."

    /** A detail of an applied edit of text that was in a form XObject. */
    const val MOVED_DETAIL =
        "This text was part of a block of content (a form XObject), so PaperKnife first moved that block onto the page itself, checking that the page still looked and read exactly the same."

    // The kinds of resources content refers to by name (ISO 32000-1, 7.8.3).
    private val CATEGORIES = arrayOf("ExtGState", "ColorSpace", "Pattern", "Shading", "XObject", "Font", "Properties")

    /**
     * @param objectTypes The types of the objects the page draws itself, as PDFium reads them.
     * @param formIndex The form XObject's index among them.
     */
    fun unwrap(file: PdfFile, page: PdfPageNode, objectTypes: List<Int>, formIndex: Int): FormUnwrapResult {
        if (file.size > PdfFile.MAX_OBJECT_NUMBER) {
            return problem(NO_ROOM_MESSAGE)
        }

        val streams = file.getContentStreams(page.dict) ?: return problem(UNREADABLE_MESSAGE)

        // PDFium joins a page's content streams with one space.
        val joined = ByteArrayOutputStream()
        for (reference in streams) {
            val stream = file.getObject(reference.number) as? CosStream
            val data = if (stream == null) null else file.decodeStream(stream)
            if (data == null || joined.size().toLong() + data.size > StreamFilters.MAX_DECODED_LENGTH) {
                return problem(UNREADABLE_MESSAGE)
            }

            joined.write(data)
            joined.write(' '.code)
        }

        val content = joined.toByteArray()
        val ops = ContentParser.parse(content) ?: return problem(UNREADABLE_MESSAGE)

        // PDFium makes a form object of every operation that draws a form XObject, in order.
        val xobjects = file.resolveDict(page.resources?.get("XObject"))
        val draws = ArrayList<FormDraw>()
        for (op in ops) {
            val name = if (op.operator == "Do" && op.operands.size == 1) op.operands[0] as? CosName else null
            val xobject = if (name == null) null else file.resolve(xobjects?.get(name.value)) as? CosStream
            if (xobject != null && file.resolveName(xobject.dict["Subtype"]) == "Form") {
                draws.add(FormDraw(op, xobject))
            }
        }

        if (formIndex < 0 || formIndex >= objectTypes.size || objectTypes[formIndex] != FPDF_PAGEOBJ_FORM ||
            draws.size != objectTypes.count { t -> t == FPDF_PAGEOBJ_FORM }
        ) {
            return problem(UNREADABLE_MESSAGE)
        }

        // A transparency group is drawn as a whole, optional content can be hidden, and a form that
        // is in the structure tree or refers to another file is a unit; on the page, none of it would be.
        val (draw, form) = draws[objectTypes.take(formIndex).count { t -> t == FPDF_PAGEOBJ_FORM }]
        val dict = form.dict
        if (dict["Group"] != null || dict["OC"] != null || dict["Ref"] != null ||
            dict["StructParents"] != null || dict["StructParent"] != null
        ) {
            return problem(UNSUPPORTED_MESSAGE)
        }

        val box = numbers(file, dict["BBox"], 4)
        val matrix = if (dict["Matrix"] == null) emptyList() else numbers(file, dict["Matrix"], 6)
        if (box == null || matrix == null) {
            return problem(UNREADABLE_MESSAGE)
        }

        var formContent = file.decodeStream(form) ?: return problem(UNREADABLE_MESSAGE)
        val formOps = ContentParser.parse(formContent) ?: return problem(UNREADABLE_MESSAGE)
        val open = openStates(formOps) ?: return problem(UNREADABLE_MESSAGE)

        val own = dict["Resources"]
        val (resources, renames) = mergeResources(file, page.resources, if (own != null) file.resolveDict(own) else null)
        if (renames.isNotEmpty()) {
            formContent = rename(formContent, formOps, renames) ?: return problem(UNREADABLE_MESSAGE)
        }

        // Line breaks around the form's content keep its first and last tokens apart from the page's.
        val before = StringBuilder("\nq ")
        if (matrix.isNotEmpty()) {
            before.append(matrix.joinToString(" ") { n -> n.raw }).append(" cm ")
        }

        val x0 = box[0].raw
        val y0 = box[1].raw
        val x1 = box[2].raw
        val y1 = box[3].raw
        before.append("$x0 $y0 m $x1 $y0 l $x1 $y1 l $x0 $y1 l h W n\n")
        val after = StringBuilder("\n")
        for (i in 0 until open) {
            after.append("Q\n")
        }

        after.append("Q\n")
        val output = ByteArrayOutputStream()
        output.write(content, 0, draw.start)
        write(output, before.toString())
        output.write(formContent)
        write(output, after.toString())
        output.write(content, draw.end, content.size - draw.end)

        val number = file.size
        val pageEntries = LinkedHashMap<String, CosObject>(page.dict.entries)
        pageEntries["Contents"] = CosRef(number, 0)
        pageEntries["Resources"] = CosDict(resources)
        val candidate = IncrementalUpdate.append(
            file,
            listOf(StreamUpdate(number, 0, output.toByteArray()), ValueUpdate(page.number, page.generation, CosDict(pageEntries))),
        )
        return FormUnwrapResult(candidate, null)
    }

    /**
     * How many graphics states the content leaves saved, which PDFium restores when the form ends;
     * null when it restores one it didn't save, or ends marked content it didn't begin, or leaves
     * a text object or marked content open: on the page, that would reach into the page's own content.
     */
    private fun openStates(ops: List<ContentOp>): Int? {
        var depth = 0
        var marks = 0
        var inText = false
        for (op in ops) {
            when (op.operator) {
                "q" -> depth++
                "Q" -> {
                    if (depth == 0) {
                        return null
                    }

                    depth--
                }
                "BMC", "BDC" -> marks++
                "EMC" -> {
                    if (marks == 0) {
                        return null
                    }

                    marks--
                }
                "BT" -> {
                    if (inText) {
                        return null
                    }

                    inText = true
                }
                "ET" -> {
                    if (!inText) {
                        return null
                    }

                    inText = false
                }
            }
        }

        return if (inText || marks != 0) null else depth
    }

    /**
     * The page's resources with the form's added: where the page uses one of the form's names for
     * something else, the form's resource gets a new name, which [MergedResources.renames] gives.
     * A form without resources of its own uses the page's.
     */
    private fun mergeResources(file: PdfFile, pageResources: CosDict?, formResources: CosDict?): MergedResources {
        val resources = LinkedHashMap<String, CosObject>(pageResources?.entries ?: emptyMap())
        val renames = LinkedHashMap<ResourceName, String>()
        if (formResources == null) {
            return MergedResources(resources, renames)
        }

        for (category in CATEGORIES) {
            val formNames = file.resolveDict(formResources[category]) ?: continue
            val names = LinkedHashMap<String, CosObject>(file.resolveDict(pageResources?.get(category))?.entries ?: emptyMap())
            for ((name, value) in formNames.entries) {
                val existing = names[name]
                if (existing == null) {
                    names[name] = value
                } else if (!sameObject(existing, value)) {
                    var n = 1
                    var newName: String
                    do {
                        newName = "${name}_${n++}"
                    } while (names.containsKey(newName) || formNames[newName] != null)

                    names[newName] = value
                    renames[ResourceName(category, name)] = newName
                }
            }

            resources[category] = CosDict(names)
        }

        val procSet = formResources["ProcSet"]
        if (!resources.containsKey("ProcSet") && procSet != null) {
            resources["ProcSet"] = procSet
        }

        return MergedResources(resources, renames)
    }

    private fun sameObject(a: CosObject, b: CosObject): Boolean = when {
        a is CosRef && b is CosRef -> a.number == b.number && a.generation == b.generation
        a is CosRef || b is CosRef -> false
        else -> CosWriter.toText(a) == CosWriter.toText(b)
    }

    /**
     * The content with the renamed resources' new names; null when an inline image might name a
     * renamed color space, as PaperKnife doesn't rewrite inline images.
     */
    private fun rename(content: ByteArray, ops: List<ContentOp>, renames: Map<ResourceName, String>): ByteArray? {
        val colorSpaces = renames.keys.any { k -> k.category == "ColorSpace" }
        val output = ByteArrayOutputStream()
        var position = 0
        for (op in ops) {
            if (op.operator == "BI" && colorSpaces) {
                return null
            }

            var operands: Array<CosObject>? = null
            for ((index, category) in resourceOperands(op)) {
                val name = if (index >= 0 && index < op.operands.size) op.operands[index] as? CosName else null
                val newName = if (name == null) null else renames[ResourceName(category, name.value)]
                if (newName != null) {
                    if (operands == null) {
                        operands = op.operands.copyOf()
                    }

                    operands[index] = CosName(newName)
                }
            }

            if (operands == null) {
                continue
            }

            val text = StringBuilder()
            for (operand in operands) {
                CosWriter.write(text, operand)
                text.append(' ')
            }

            text.append(op.operator)
            output.write(content, position, op.start - position)
            write(output, text.toString())
            position = op.end
        }

        output.write(content, position, content.size - position)
        return output.toByteArray()
    }

    /** The operands of an operation that name a resource, and the kind of resource each names. */
    private fun resourceOperands(op: ContentOp): List<ResourceOperand> = when (op.operator) {
        "Tf" -> listOf(ResourceOperand(0, "Font"))
        "Do" -> listOf(ResourceOperand(0, "XObject"))
        "gs" -> listOf(ResourceOperand(0, "ExtGState"))
        "CS", "cs" -> listOf(ResourceOperand(0, "ColorSpace"))
        "SCN", "scn" -> listOf(ResourceOperand(op.operands.size - 1, "Pattern"))
        "sh" -> listOf(ResourceOperand(0, "Shading"))
        "BDC", "DP" -> listOf(ResourceOperand(1, "Properties"))
        else -> emptyList()
    }

    /** The numbers of an array of exactly [count] numbers, or null. */
    private fun numbers(file: PdfFile, value: CosObject?, count: Int): List<CosNumber>? {
        val array = file.resolveArray(value)
        if (array == null || array.count != count) {
            return null
        }

        val numbers = ArrayList<CosNumber>(count)
        for (i in 0 until count) {
            numbers.add(file.resolve(array[i]) as? CosNumber ?: return null)
        }

        return numbers
    }

    private fun write(output: ByteArrayOutputStream, text: String) = output.write(text.toByteArray(Charsets.ISO_8859_1))

    private fun problem(message: String): FormUnwrapResult = FormUnwrapResult(null, message)

    /** An operation that draws a form XObject, and the form (C#'s `(ContentOp Op, CosStream Form)`). */
    private data class FormDraw(val op: ContentOp, val form: CosStream)

    /** A resource's kind and name (C#'s `(string Category, string Name)`). */
    private data class ResourceName(val category: String, val name: String)

    /** An operand that names a resource, and the kind of resource it names (C#'s `(int Index, string Category)`). */
    private data class ResourceOperand(val index: Int, val category: String)

    /** The page's resources with the form's, and the form's renamed resources (C#'s `(Resources, Renames)`). */
    private data class MergedResources(val resources: MutableMap<String, CosObject>, val renames: Map<ResourceName, String>)
}
