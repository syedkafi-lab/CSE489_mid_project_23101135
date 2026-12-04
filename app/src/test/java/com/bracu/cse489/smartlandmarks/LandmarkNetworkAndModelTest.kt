package com.bracu.cse489.smartlandmarks

import com.bracu.cse489.smartlandmarks.model.LandmarkDto
import com.bracu.cse489.smartlandmarks.model.LandmarkEntity
import com.bracu.cse489.smartlandmarks.model.VisitLandmarkRequest
import com.bracu.cse489.smartlandmarks.network.LandmarkNetworkClient
import com.bracu.cse489.smartlandmarks.network.LandmarkNetworkClient.toPlainTextBody
import com.bracu.cse489.smartlandmarks.ui.LandmarkSortOrder
import com.bracu.cse489.smartlandmarks.ui.filterAndSortLandmarks
import com.bracu.cse489.smartlandmarks.ui.interpolateScoreColor
import com.google.gson.JsonSyntaxException
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * JVM unit tests verifying the API contract (`openapi.json`), Retrofit encodings
 * (JSON vs `@Multipart` vs `@FormUrlEncoded`), OkHttp `ApiKeyInterceptor`,
 * error handling (403 / 404), DTO sanitization, and score sorting/filtering.
 */
class LandmarkNetworkAndModelTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun getLandmarks_injectsApiKeyAndMapsNullablePhpFieldsSafely() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    [
                      {
                        "id": 3,
                        "title": "Saint Martin's Island",
                        "lat": 20.6229,
                        "lon": 92.322,
                        "image": "uploads/1786430640_5629.jpg",
                        "is_active": 1,
                        "visit_count": 4,
                        "avg_distance": 812.35,
                        "score": 27.8
                      },
                      {
                        "id": 9,
                        "title": null,
                        "lat": 23.8103,
                        "lon": 90.4125,
                        "image": null,
                        "is_active": 1,
                        "visit_count": null,
                        "avg_distance": null,
                        "score": null
                      }
                    ]
                    """.trimIndent()
                )
        )

        val api = LandmarkNetworkClient.create(
            baseUrl = server.url("/").toString(),
            apiKeyProvider = { "23101135" },
            enableLogging = false
        )

        val response = api.getLandmarks()
        assertTrue(response.isSuccessful)

        val recorded = server.takeRequest()
        assertEquals("GET", recorded.method)
        assertEquals("get_landmarks", recorded.requestUrl?.queryParameter("action"))
        assertEquals("23101135", recorded.requestUrl?.queryParameter("key"))

        val entities = response.body().orEmpty().mapNotNull { it.toEntity(syncedAtMillis = 1000L) }
        assertEquals(2, entities.size)
        assertEquals(
            "https://labs.anontech.info/cse489/exm3/uploads/1786430640_5629.jpg",
            entities[0].resolvedImageUrl("https://labs.anontech.info/cse489/exm3/")
        )
        assertEquals("Landmark #9", entities[1].title)
        assertNull(entities[1].resolvedImageUrl("https://labs.anontech.info/cse489/exm3/"))
        assertEquals(0, entities[1].visitCount)
        assertEquals(0.0, entities[1].score, 0.001)
    }

    @Test
    fun visitLandmark_andGetJobStatus_verifyAsyncJsonContract() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"job_id": 42, "status": "pending"}""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"job_id": 42, "status": "done", "distance": 123.45}""")
        )

        val api = LandmarkNetworkClient.create(
            baseUrl = server.url("/").toString(),
            apiKeyProvider = { "23101135" },
            enableLogging = false
        )

        val visitResp = api.visitLandmark(request = VisitLandmarkRequest(1, 23.7, 90.4))
        assertTrue(visitResp.isSuccessful)
        assertEquals(42, visitResp.body()?.jobId)
        assertEquals("pending", visitResp.body()?.status)

        val visitReq = server.takeRequest()
        assertTrue(visitReq.getHeader("Content-Type")?.contains("application/json") == true)
        val bodyStr = visitReq.body.readUtf8()
        assertTrue(bodyStr.contains("\"landmark_id\":1"))
        assertTrue(bodyStr.contains("\"user_lat\":23.7"))
        assertTrue(bodyStr.contains("\"user_lon\":90.4"))
        assertEquals("23101135", visitReq.requestUrl?.queryParameter("key"))

        val jobResp = api.getJobStatus(jobId = 42)
        assertTrue(jobResp.isSuccessful)
        assertEquals("done", jobResp.body()?.status)
        assertEquals(123.45, jobResp.body()?.distance ?: 0.0, 0.001)

        val jobReq = server.takeRequest()
        assertEquals("get_job_status", jobReq.requestUrl?.queryParameter("action"))
        assertEquals("42", jobReq.requestUrl?.queryParameter("job_id"))
        assertEquals("23101135", jobReq.requestUrl?.queryParameter("key"))
    }

    @Test
    fun createLandmark_usesMultipartFormDataWithUnquotedTextParts() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"id": "11"}""")
        )

        val api = LandmarkNetworkClient.create(
            baseUrl = server.url("/").toString(),
            apiKeyProvider = { "23101135" },
            enableLogging = false
        )

        val dummyJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
            .toRequestBody("image/jpeg".toMediaType())
        val imagePart = MultipartBody.Part.createFormData("image", "photo.jpg", dummyJpeg)

        val resp = api.createLandmark(
            title = "Ahsan Manzil".toPlainTextBody(),
            lat = "23.7086".toPlainTextBody(),
            lon = "90.4060".toPlainTextBody(),
            image = imagePart
        )
        assertTrue(resp.isSuccessful)
        assertEquals("11", resp.body()?.id)

        val req = server.takeRequest()
        assertTrue(req.getHeader("Content-Type")?.startsWith("multipart/form-data") == true)
        val rawMultipart = req.body.readUtf8()
        assertTrue(rawMultipart.contains("name=\"title\""))
        assertTrue(rawMultipart.contains("Ahsan Manzil"))
        assertFalse(rawMultipart.contains("\"Ahsan Manzil\""))
        assertTrue(rawMultipart.contains("name=\"image\"; filename=\"photo.jpg\""))
    }

    @Test
    fun deleteAndRestoreLandmark_useFormUrlEncoded() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status": "deleted"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status": "restored"}"""))

        val api = LandmarkNetworkClient.create(
            baseUrl = server.url("/").toString(),
            apiKeyProvider = { "23101135" },
            enableLogging = false
        )

        val deleteResp = api.deleteLandmark(id = 7)
        assertEquals("deleted", deleteResp.body()?.status)
        val deleteReq = server.takeRequest()
        assertTrue(
            deleteReq.getHeader("Content-Type")?.contains("application/x-www-form-urlencoded") == true
        )
        assertEquals("id=7", deleteReq.body.readUtf8())

        val restoreResp = api.restoreLandmark(id = 7)
        assertEquals("restored", restoreResp.body()?.status)
        val restoreReq = server.takeRequest()
        assertTrue(
            restoreReq.getHeader("Content-Type")?.contains("application/x-www-form-urlencoded") == true
        )
        assertEquals("id=7", restoreReq.body.readUtf8())
    }

    @Test
    fun parseError_identifies403InvalidKeyAnd404AndNonJsonBodies() {
        val forbiddenBody = """{"error": "invalid_or_expired_key"}"""
            .toResponseBody("application/json".toMediaType())
        val ex403 = LandmarkNetworkClient.parseError(403, forbiddenBody)
        assertTrue(ex403.isInvalidKey)
        assertEquals("invalid_or_expired_key", ex403.errorCode)

        val job404Body = """{"error": "job_not_found"}"""
            .toResponseBody("application/json".toMediaType())
        val ex404 = LandmarkNetworkClient.parseError(404, job404Body)
        assertTrue(ex404.isNotFound)
        assertFalse(ex404.isInvalidKey)
        assertEquals("job_not_found", ex404.errorCode)

        val htmlBody = "<html><body>Gateway Error</body></html>"
            .toResponseBody("text/html".toMediaType())
        val ex502 = LandmarkNetworkClient.parseError(502, htmlBody)
        assertEquals(502, ex502.httpCode)
        assertNull(ex502.errorCode)
        assertNotNull(ex502.message)

        val messageFieldBody = """{"message": "upload_too_large"}"""
            .toResponseBody("application/json".toMediaType())
        val ex413 = LandmarkNetworkClient.parseError(413, messageFieldBody)
        assertEquals("upload_too_large", ex413.errorCode)
    }

    @Test
    fun friendlyNetworkException_mapsDnsTimeoutAndNonJsonSafely() {
        val dns = LandmarkNetworkClient.toFriendlyNetworkException(UnknownHostException("offline"))
        assertTrue(dns is IOException)
        assertTrue(dns.message?.contains("internet connection") == true)

        val timeout = LandmarkNetworkClient.toFriendlyNetworkException(SocketTimeoutException("timeout"))
        assertTrue(timeout is IOException)
        assertTrue(timeout.message?.contains("timed out") == true)

        val badJson = LandmarkNetworkClient.toFriendlyNetworkException(JsonSyntaxException("html"))
        assertTrue(badJson is IOException)
        assertTrue(badJson.message?.contains("non-JSON") == true)
    }

    @Test
    fun dtoValidation_rejectsNonFiniteCoordinates() {
        val invalidDto = LandmarkDto(id = 5, title = "Broken", lat = Double.NaN, lon = 90.4)
        assertNull(invalidDto.toEntity())
    }

    @Test
    fun filterAndSortLandmarks_andScoreColors_workDeterministically() {
        val sample = listOf(
            LandmarkEntity(1, "Negative", 23.6, 90.3, "", 1, 0, 0.0, -5.5, 0L),
            LandmarkEntity(2, "Low", 23.7, 90.4, "", 1, 1, 100.0, 10.0, 0L),
            LandmarkEntity(3, "High", 23.8, 90.5, "", 1, 5, 50.0, 48.0, 0L),
            LandmarkEntity(4, "Mid", 23.9, 90.6, "", 1, 3, 75.0, 25.0, 0L)
        )

        val allItems = filterAndSortLandmarks(sample, minScore = Double.NEGATIVE_INFINITY, LandmarkSortOrder.SCORE_DESC)
        assertEquals(listOf(3, 4, 2, 1), allItems.map { it.id })

        val highToLow = filterAndSortLandmarks(sample, minScore = 20.0, LandmarkSortOrder.SCORE_DESC)
        assertEquals(listOf(3, 4), highToLow.map { it.id })

        val lowToHigh = filterAndSortLandmarks(sample, minScore = -10.0, LandmarkSortOrder.SCORE_ASC)
        assertEquals(listOf(1, 2, 4, 3), lowToHigh.map { it.id })

        val lowColor = interpolateScoreColor(0.0f)
        val highColor = interpolateScoreColor(1.0f)
        assertTrue(lowColor.red > highColor.red)
        assertTrue(highColor.green > lowColor.green)
    }
}
