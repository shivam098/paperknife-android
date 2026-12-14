package paperknife.core

import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import paperknife.core.content.ContentPage
import paperknife.core.editing.FormUnwrap
import paperknife.core.editing.TextEquivalence
import paperknife.core.syntax.PdfFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Text drawn by form XObjects, as in PDFs printed to a new PDF, some of which put each whole page
 * in one: PaperKnife reads it, and edits it by moving the form's content onto the page first.
 */
class FormTextTests {
    @Test
    fun textRunsIncludeTextInFormXObjectsWhereThePageDrawsIt() {
        DocumentSession.fromSnapshot(FormPdf.singlePage(SCALED_PAGE, scaledForm)).use { inForm ->
            DocumentSession.fromSnapshot(PdfSnapshot.fromBytes(RawPdf.singlePage(SAME_TEXT_ON_THE_PAGE))).use { onPage ->
                val run = inForm.getTextRuns(0).single()
                val expected = onPage.getTextRuns(0).single()

                assertEquals("Hello World", run.text)
                assertEquals(expected.fontSize, run.fontSize, 0.01f)
                assertSameBounds(expected.bounds, run.bounds)
                assertEquals("Hello World", inForm.hitTestText(0, 612, 792, 150, 792 - 418)?.text)
            }
        }
    }

    @Test
    fun textRunsKeepTheTextOfTwoFormXObjectsApart() {
        // "World" starts a space after "Hello" (2278 + 278 units at 12 points), but in the next form.
        DocumentSession.fromSnapshot(FormPdf.singlePage(TWO_FORMS_PAGE, *twoFormsOnOneLine)).use { session ->
            assertEquals(listOf("Hello", "World"), session.getTextRuns(0).map { r -> r.text })
        }
    }

    @Test
    fun replaceTextInFormXObjectMovesItsContentOntoThePageInOneStep() {
        DocumentSession.fromSnapshot(FormPdf.singlePage(FormPdf.PRINTED_PAGE, FormPdf.printedForm)).use { session ->
            val original = session.currentSnapshot
            val other = find(session, "This line must not move")

            val result = session.replaceText(0, find(session, "Hello World").objectIndex, "Hello PaperKnife")

            assertEquals(EditStatus.Applied, result.status)
            assertEquals(listOf(FormUnwrap.MOVED_DETAIL), result.details)
            assertEquals("Hello PaperKnife", result.textRun?.text)
            assertTrue(startsWith(session.currentSnapshot.span, original.span))
            assertFalse(pageContent(session, 0).contains("/Fm1 Do"))
            assertEquals(other.bounds, find(session, "This line must not move").bounds)

            assertTrue(session.undo())
            assertSame(original, session.currentSnapshot)
            assertFalse(session.isModified)
            assertFalse(session.canUndo)
            assertTrue(session.redo())
            assertEquals("Hello PaperKnife", find(session, "Hello PaperKnife").text)
        }
    }

    @Test
    fun replaceTextInNestedFormXObjectsApplies() {
        DocumentSession.fromSnapshot(FormPdf.singlePage(SCALED_PAGE, *nestedForms)).use { session ->
            val before = find(session, "Hello World")

            // No letter of either text goes below the baseline, so the bottoms show where the baselines are.
            val result = session.replaceText(0, before.objectIndex, "Hello Nested World")

            assertEquals(EditStatus.Applied, result.status)
            val run = result.textRun!!
            assertEquals(before.fontSize, run.fontSize, 0.01f)
            assertEquals(before.bounds.left, run.bounds.left, 0.01f)
            assertEquals(before.bounds.bottom, run.bounds.bottom, 0.01f)
        }
    }

    @Test
    fun replaceTextInFormXObjectSharedWithAnotherPageLeavesTheOtherPageAlone() {
        DocumentSession.fromSnapshot(FormPdf.build(listOf(FormPdf.PRINTED_PAGE, FormPdf.PRINTED_PAGE), FormPdf.printedForm)).use { session ->
            val otherPage = session.getTextRuns(1)

            val result = session.replaceText(0, find(session, "Hello World").objectIndex, "Hello PaperKnife")

            assertEquals(EditStatus.Applied, result.status)
            assertEquals(otherPage, session.getTextRuns(1))
            assertTrue(pageContent(session, 1).contains("/Fm1 Do"))
        }
    }

    @Test
    fun replaceTextInFormXObjectKeepsTheFormsOwnResources() {
        DocumentSession.fromSnapshot(FormPdf.singlePage(PAGE_TEXT_THEN_FORM, formWithItsOwnF1)).use { session ->
            val result = session.replaceText(0, find(session, "Hello World").objectIndex, "Hello PaperKnife")

            assertEquals(EditStatus.Applied, result.status)
            assertEquals("Helvetica-Bold", result.textRun?.fontName)
            assertEquals("Helvetica", find(session, "Page text").fontName)
        }
    }

    @Test
    fun replaceTextInFormXObjectThatLeavesStatesSavedKeepsTheRestOfThePage() {
        DocumentSession.fromSnapshot(FormPdf.singlePage("/Fm1 Do BT /F1 12 Tf 72 100 Td (After the form) Tj ET\n", formLeavingStatesSaved)).use { session ->
            val after = find(session, "After the form")

            val result = session.replaceText(0, find(session, "Hello World").objectIndex, "Hello PaperKnife")

            assertEquals(EditStatus.Applied, result.status)
            assertEquals(after.bounds, find(session, "After the form").bounds)
        }
    }

    @Test
    fun replaceTextInFormXObjectThroughPdfiumsPageRewriteApplies() {
        DocumentSession.fromSnapshot(FormPdf.singlePage(FormPdf.PRINTED_PAGE, FormXObject(RawPdf.BASE_CONTENT))).use { session ->
            session.useContentEditing = false
            val original = session.currentSnapshot

            val result = session.replaceText(0, find(session, "Hello World").objectIndex, "Hello PaperKnife")

            assertEquals(EditStatus.Applied, result.status)
            assertEquals(listOf(FormUnwrap.MOVED_DETAIL), result.details)
            assertTrue(session.undo())
            assertSame(original, session.currentSnapshot)
        }
    }

    @Test
    fun findTextRunAcrossUndoAndRedoOfAnEditInAFormFindsTheEditedLine() {
        DocumentSession.fromSnapshot(FormPdf.singlePage(FormPdf.PRINTED_PAGE, FormPdf.printedForm)).use { session ->
            val edited = session.replaceText(0, find(session, "This line must not move").objectIndex, "This line moved").textRun!!

            // Moving the form onto the page numbered its objects anew: the edited line's index now names another line.
            assertTrue(session.undo())
            assertNotEquals("This line must not move", session.getTextRun(0, edited.objectIndex)?.text)
            val original = session.findTextRun(0, edited)
            assertEquals("This line must not move", original?.text)

            assertTrue(session.redo())
            assertEquals("This line moved", session.findTextRun(0, original!!)?.text)
        }
    }

    @Test
    fun replaceTextOnThePagesOwnTextLeavesItsFormXObjectsAlone() {
        DocumentSession.fromSnapshot(FormPdf.singlePage(PAGE_TEXT_THEN_FORM, FormPdf.printedForm)).use { session ->
            val inForm = find(session, "Hello World")

            val result = session.replaceText(0, find(session, "Page text").objectIndex, "Page text, edited")

            assertEquals(EditStatus.Applied, result.status)
            assertTrue(result.details.isEmpty())
            assertTrue(pageContent(session, 0).contains("/Fm1 Do"))
            assertEquals(inForm, find(session, "Hello World"))
        }
    }

    /** `ReplaceText_InFormXObjectPaperKnifeCannotTakeApart_IsRefused`, a test for each of its rows. */
    @TestFactory
    fun replaceTextInFormXObjectPaperKnifeCannotTakeApartIsRefused(): List<DynamicTest> = listOf(
        Triple("/Group << /S /Transparency >>", RawPdf.BASE_CONTENT, FormUnwrap.UNSUPPORTED_MESSAGE),
        Triple("/OC << /Type /OCG /Name (Layer) >>", RawPdf.BASE_CONTENT, FormUnwrap.UNSUPPORTED_MESSAGE),
        Triple("/StructParents 0", RawPdf.BASE_CONTENT, FormUnwrap.UNSUPPORTED_MESSAGE),
        Triple("", "Q " + RawPdf.BASE_CONTENT, FormUnwrap.UNREADABLE_MESSAGE), // restores a state it didn't save
        Triple("", "/Span BMC " + RawPdf.BASE_CONTENT, FormUnwrap.UNREADABLE_MESSAGE), // leaves marked content open
    ).map { (entries, content, message) ->
        DynamicTest.dynamicTest("entries “$entries”, content “${content.substringBefore('\n')}”") {
            DocumentSession.fromSnapshot(FormPdf.singlePage(FormPdf.PRINTED_PAGE, FormXObject(content, entries))).use { session ->
                val original = session.currentSnapshot
                val version = session.version

                val result = session.replaceText(0, find(session, "Hello World").objectIndex, "Hello PaperKnife")

                assertRefused(session, original, version, result, message)
            }
        }
    }

    @Test
    fun replaceTextInFormXObjectOfEncryptedPdfIsRefused() {
        DocumentSession.fromSnapshot(CorpusDocuments.formInEncryptedPdf()).use { session ->
            val original = session.currentSnapshot
            val version = session.version

            val result = session.replaceText(0, find(session, "Hello World").objectIndex, "Hello PaperKnife")

            assertRefused(session, original, version, result, FormUnwrap.ENCRYPTED_MESSAGE)
        }
    }

    /** The edit was refused and left the document exactly as it was. */
    private fun assertRefused(session: DocumentSession, original: PdfSnapshot, version: Int, result: EditResult, message: String) {
        assertEquals(EditStatus.Rejected, result.status)
        assertEquals(EditRejection.PageNotEditable, result.rejection)
        assertEquals(message, result.message)
        assertSame(original, session.currentSnapshot)
        assertEquals(version, session.version)
        assertFalse(session.canUndo)
        assertTrue(session.getTextRuns(0).any { r -> r.text == "Hello World" })
    }

    private fun assertSameBounds(expected: PdfRect, actual: PdfRect) {
        assertEquals(expected.left, actual.left, 0.01f)
        assertEquals(expected.bottom, actual.bottom, 0.01f)
        assertEquals(expected.right, actual.right, 0.01f)
        assertEquals(expected.top, actual.top, 0.01f)
    }

    /** A page's content, decoded. */
    private fun pageContent(session: DocumentSession, page: Int): String {
        val file = PdfFile.tryOpen(session.currentSnapshot.memory)!!
        return String(ContentPage.tryLoad(file, file.getPages()!!, page)!!.content, Charsets.ISO_8859_1)
    }

    private fun find(session: DocumentSession, text: String): PdfTextRun =
        session.getTextRuns(0).single { r -> TextEquivalence.areEquivalent(r.text, text) }

    /** C#'s `span.StartsWith(prefix)`. */
    private fun startsWith(bytes: ByteArray, prefix: ByteArray): Boolean =
        bytes.size >= prefix.size && prefix.indices.all { i -> bytes[i] == prefix[i] }

    internal companion object {
        /** A page that draws [scaledForm] at half size. */
        const val SCALED_PAGE = "q 0.5 0 0 0.5 100 50 cm /Fm1 Do Q\n"

        /** The text of [scaledForm] as the page draws it: 12 points at (146, 415). */
        const val SAME_TEXT_ON_THE_PAGE = "BT /F1 12 Tf 146 415 Td (Hello World) Tj ET\n"

        /** The page text of [replaceTextOnThePagesOwnTextLeavesItsFormXObjectsAlone], before a printed form. */
        const val PAGE_TEXT_THEN_FORM = "BT /F1 12 Tf 72 760 Td (Page text) Tj ET /Fm1 Do\n"

        /** A page that draws the [twoFormsOnOneLine]. */
        const val TWO_FORMS_PAGE = "/Fm1 Do /Fm2 Do\n"

        /** Two forms that draw a word each, on one line, a space apart. */
        val twoFormsOnOneLine = arrayOf(
            FormXObject("BT /F1 12 Tf 72 700 Td (Hello) Tj ET\n"),
            FormXObject("BT /F1 12 Tf 102.672 700 Td (World) Tj ET\n"),
        )

        /** "Hello World" at 24 points, moved by the form's matrix. */
        val scaledForm = FormXObject("BT /F1 24 Tf 72 700 Td (Hello World) Tj ET\n", "/Matrix [1 0 0 1 20 30]")

        /** Two forms, one inside the other, each moved and scaled, drawing "Hello World" at 12 points at (151, 370). */
        val nestedForms = arrayOf(
            FormXObject("q 1 0 0 1 10 10 cm /Fm2 Do Q\n", "/Matrix [1 0 0 1 20 30]"),
            FormXObject("BT /F1 12 Tf 36 300 Td (Hello World) Tj ET\n", "/Matrix [2 0 0 2 0 0]"),
        )

        /** A form whose /F1 is Helvetica-Bold, while the page's /F1 is Helvetica. */
        val formWithItsOwnF1 = FormXObject("BT /F1 24 Tf 72 700 Td (Hello World) Tj ET\n", resources = "<< /Font << /F1 4 0 R >> >>")

        /**
         * A form, moved down, that leaves two graphics states saved, with its scaling and its color:
         * PDFium restores both, and the form's move, when the form ends, and on the page all three
         * must end there too.
         */
        val formLeavingStatesSaved = FormXObject(
            "q 2 0 0 2 0 0 cm q 0 0 1 rg BT /F1 12 Tf 36 350 Td (Hello World) Tj ET\n",
            "/Matrix [1 0 0 1 0 -100]",
        )
    }
}
