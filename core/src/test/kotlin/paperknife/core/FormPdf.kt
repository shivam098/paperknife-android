package paperknife.core

/**
 * A form XObject of a [FormPdf] document.
 *
 * @param content What it draws.
 * @param entries More entries of its dictionary, such as /Matrix or /Group.
 * @param resources Its /Resources; by default the font /F1 and, by name, the forms after it.
 * @param bBox Its bounding box, which clips what it draws.
 */
internal data class FormXObject(val content: String, val entries: String = "", val resources: String? = null, val bBox: String = "0 0 612 792")

/**
 * Hand-written PDFs (Latin-1) that draw text in form XObjects, as PDFs printed to a new PDF do:
 * some programs put each whole page in one. Pages name the forms /Fm1, /Fm2 and so on, in the
 * order given, and have the fonts /F1, Helvetica, and /F2, Helvetica-Bold. Fonts that aren't
 * embedded are drawn with whatever font each system substitutes; Helvetica's substitutes are close
 * enough everywhere for the conformance corpus, while Android draws Courier with taller letters.
 */
internal object FormPdf {
    /**
     * A page as PDFium writes one it puts in a form XObject: an empty text object, then the form.
     */
    const val PRINTED_PAGE = "q BT 36 806.4 Td ET Q q 1 0 0 1 0 0 cm /Fm1 Do Q\n"

    /** The form of [PRINTED_PAGE]: [RawPdf.BASE_CONTENT], and a red box its bounding box cuts in half. */
    val printedForm = FormXObject(RawPdf.BASE_CONTENT + "0.86 0.16 0.16 rg 300 300 200 100 re f\n", bBox = "0 0 400 792")

    fun singlePage(content: String, vararg forms: FormXObject): PdfSnapshot = build(listOf(content), *forms)

    fun build(pages: List<String>, vararg forms: FormXObject): PdfSnapshot {
        // Objects 1 to 4 are the catalog, the page tree and the fonts; the forms follow, then the pages.
        val firstForm = 5
        val objects = mutableListOf(
            "<< /Type /Catalog /Pages 2 0 R >>",
            "",
            "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>",
            "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold /Encoding /WinAnsiEncoding >>",
        )

        fun forms(first: Int): String = (first until forms.size).joinToString(" ") { i -> "/Fm${i + 1} ${firstForm + i} 0 R" }
        for (i in forms.indices) {
            val form = forms[i]
            val resources = form.resources ?: "<< /Font << /F1 3 0 R >> /XObject << ${forms(i + 1)} >> >>"
            objects.add(
                "<< /Type /XObject /Subtype /Form /BBox [${form.bBox}] ${form.entries} /Resources $resources " +
                    "/Length ${form.content.toByteArray(Charsets.ISO_8859_1).size} >>\nstream\n${form.content}\nendstream",
            )
        }

        val kids = ArrayList<Int>()
        for (content in pages) {
            kids.add(objects.size + 1)
            objects.add(
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents ${objects.size + 2} 0 R " +
                    "/Resources << /Font << /F1 3 0 R /F2 4 0 R >> /XObject << ${forms(0)} >> >> >>",
            )
            objects.add(RawPdf.stream(content))
        }

        objects[1] = "<< /Type /Pages /Kids [${kids.joinToString(" ") { k -> "$k 0 R" }}] /Count ${kids.size} >>"
        return PdfSnapshot.fromBytes(RawPdf.writeWithTable(objects))
    }
}
