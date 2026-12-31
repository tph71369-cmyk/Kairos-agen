package com.kairos.agent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.files.FileAssistantEngine
import com.kairos.agent.files.FileCategory
import com.kairos.agent.files.VisualQaEngine
import com.kairos.agent.files.VisualQaResult
import com.kairos.agent.memory.KairosWikiStore
import com.kairos.agent.tasks.TaskRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Stage5FileAndVisionTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        FileAssistantEngine.clearRecentFiles(context)
    }

    @Test
    fun fileClassifierMapsCommonTypesAccurately() {
        assertEquals(FileCategory.PDF, FileAssistantEngine.classifyFile("syllabus.pdf", "application/pdf"))
        assertEquals(FileCategory.CODE, FileAssistantEngine.classifyFile("MainActivity.kt", "application/octet-stream"))
        assertEquals(FileCategory.CSV_JSON, FileAssistantEngine.classifyFile("scores.csv", "text/csv"))
        assertEquals(FileCategory.TEXT, FileAssistantEngine.classifyFile("notes.md", "text/plain"))
        assertEquals(FileCategory.IMAGE, FileAssistantEngine.classifyFile("diagram.png", "image/png"))
        assertEquals(FileCategory.OTHER, FileAssistantEngine.classifyFile("archive.bin", "application/octet-stream"))
    }

    @Test
    fun localSummarizerSearchWikiAndTasksWorkEndToEnd() {
        val sample = """
            # Electrostatics Chapter 1
            Coulomb's law: F = k * q1 * q2 / r^2
            - Electric field intensity E = F / q
            - TODO: Submit lab report by Friday
            - Review dipole derivation before exam
        """.trimIndent()

        val extracted = FileAssistantEngine.extractTextFromStream(
            ByteArrayInputStream(sample.toByteArray(Charsets.UTF_8)),
            FileCategory.TEXT
        )
        val summary = FileAssistantEngine.summarizeTextLocally("electrostatics.md", extracted)
        assertEquals("Electrostatics Chapter 1", summary.headline)
        assertTrue(summary.keyPoints.isNotEmpty())
        assertTrue(summary.actionItems.size >= 2)

        val hits = FileAssistantEngine.searchWithinText(extracted, "dipole")
        assertEquals(1, hits.size)
        assertEquals(5, hits.first().lineNumber)

        val fileName = FileAssistantEngine.saveSummaryToWiki(context, "electrostatics.md", summary)
        assertTrue(fileName.endsWith(".md"))
        val snippets = KairosWikiStore.getInstance(context).retrieveTopSnippets("Electrostatics", limit = 2)
        assertTrue(snippets.isNotEmpty())

        val created = FileAssistantEngine.createTasksFromActionItems(context, "electrostatics.md", summary)
        assertTrue(created >= 2)
        val tasks = TaskRepository.getInstance(context).tasks.value
        assertTrue(tasks.any { it.notes.contains("electrostatics.md") })
    }

    @Test
    fun visualQaHonorsLocalOnlyModeAndMissingKeys() = runBlocking {
        val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())

        val localOnlyRes = VisualQaEngine.analyzeImage(
            jpegBytes = fakeJpeg,
            question = "Explain this diagram",
            settings = KairosSettings(localOnlyMode = true, geminiApiKey = "test-key-12345")
        )
        assertTrue(localOnlyRes is VisualQaResult.NeedsConfiguration)
        assertTrue((localOnlyRes as VisualQaResult.NeedsConfiguration).message.contains("Local-only"))

        val unconfiguredRes = VisualQaEngine.analyzeImage(
            jpegBytes = fakeJpeg,
            question = "What is this?",
            settings = KairosSettings(localOnlyMode = false, geminiApiKey = "", groqApiKey = "")
        )
        assertTrue(unconfiguredRes is VisualQaResult.NeedsConfiguration)
    }

    @Test
    fun visualQaRequestAndResponseCodecsWorkForGeminiAndGroq() {
        val jpeg = byteArrayOf(1, 2, 3, 4)

        val geminiReq = VisualQaEngine.buildGeminiRequestJson("Read formula", jpeg)
        val geminiParts = geminiReq.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
        assertEquals("Read formula", geminiParts.getJSONObject(0).getString("text"))
        assertEquals("image/jpeg", geminiParts.getJSONObject(1).getJSONObject("inlineData").getString("mimeType"))

        val groqReq = VisualQaEngine.buildGroqRequestJson("llama-vision", "Summarize", jpeg)
        assertEquals("llama-vision", groqReq.getString("model"))
        val groqContent = groqReq.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
        assertTrue(groqContent.getJSONObject(1).getJSONObject("image_url").getString("url").startsWith("data:image/jpeg;base64,"))

        val parsedGemini = VisualQaEngine.parseGeminiAnswer(
            """{"candidates":[{"content":{"parts":[{"text":"F = ma"}]}}]}"""
        )
        assertEquals("F = ma", parsedGemini)

        val parsedGroq = VisualQaEngine.parseOpenAiAnswer(
            """{"choices":[{"message":{"content":"Velocity-time graph"}}]}"""
        )
        assertEquals("Velocity-time graph", parsedGroq)

        assertNull(VisualQaEngine.parseGeminiAnswer("""{"candidates":[]}"""))
        assertNotNull(parsedGroq)
    }
}
