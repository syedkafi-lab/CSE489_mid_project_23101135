package com.bracu.cse489.smartlandmarks.network

import com.bracu.cse489.smartlandmarks.BuildConfig
import com.bracu.cse489.smartlandmarks.model.ActionStatusResponse
import com.bracu.cse489.smartlandmarks.model.ApiErrorResponse
import com.bracu.cse489.smartlandmarks.model.ApiException
import com.bracu.cse489.smartlandmarks.model.CreateLandmarkResponse
import com.bracu.cse489.smartlandmarks.model.JobStatusResponse
import com.bracu.cse489.smartlandmarks.model.LandmarkDto
import com.bracu.cse489.smartlandmarks.model.VisitLandmarkRequest
import com.bracu.cse489.smartlandmarks.model.VisitLandmarkResponse
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonParseException
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.Body
import retrofit2.http.Field
import retrofit2.http.FormUrlEncoded
import retrofit2.http.GET
import retrofit2.http.Multipart
import retrofit2.http.POST
import retrofit2.http.Part
import retrofit2.http.Query
import java.io.EOFException
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * ============================================================================
 * LandmarkApiService.kt — Retrofit API Contract, OkHttp Client & Key Interceptor
 * ============================================================================
 *
 * WHY THIS FILE EXISTS:
 * The CSE 489 backend is a single PHP script (`api.php`) hosted at
 * `https://labs.anontech.info/cse489/exm3/` that routes by `?action=...` and
 * authenticates every call via `?key=23101135`.
 *
 * Different endpoints require DIFFERENT HTTP request encodings:
 * - `visit_landmark`: `application/json` (`@Body`)
 * - `create_landmark`: `multipart/form-data` (`@Multipart`, required so PHP `$_FILES` receives the image)
 * - `delete_landmark` & `restore_landmark`: `application/x-www-form-urlencoded` (`@FormUrlEncoded`)
 *
 * Centralizing the OkHttp `ApiKeyInterceptor` guarantees `?key=...` is attached to every request
 * automatically, and isolating `BuildConfig.API_KEY` lets you swap keys in one line.
 */
interface LandmarkApiService {

    /**
     * Fetches all active (non-soft-deleted) landmarks with server-computed scores.
     * Endpoint: `GET api.php?action=get_landmarks&key=...`
     */
    @GET("api.php")
    suspend fun getLandmarks(
        @Query("action") action: String = "get_landmarks"
    ): Response<List<LandmarkDto>>

    /**
     * Queues an asynchronous visit calculation on the server and returns a `job_id`.
     * Endpoint: `POST api.php?action=visit_landmark&key=...` (Content-Type: application/json)
     */
    @POST("api.php")
    suspend fun visitLandmark(
        @Query("action") action: String = "visit_landmark",
        @Body request: VisitLandmarkRequest
    ): Response<VisitLandmarkResponse>

    /**
     * Polls the status of a previously queued visit job (`pending`, `done`, or `failed`).
     * Endpoint: `GET api.php?action=get_job_status&key=...&job_id=...`
     */
    @GET("api.php")
    suspend fun getJobStatus(
        @Query("action") action: String = "get_job_status",
        @Query("job_id") jobId: Int
    ): Response<JobStatusResponse>

    /**
     * Creates a new landmark using `multipart/form-data` so PHP populates `$_POST` and `$_FILES`.
     *
     * IMPORTANT: Scalar parts (`title`, `lat`, `lon`) MUST be [RequestBody] with `text/plain`
     * instead of raw `String`s, because Retrofit's Gson converter otherwise wraps `String` parts
     * in literal JSON quotes (`"Title"`).
     *
     * Endpoint: `POST api.php?action=create_landmark&key=...`
     */
    @Multipart
    @POST("api.php")
    suspend fun createLandmark(
        @Query("action") action: String = "create_landmark",
        @Part("title") title: RequestBody,
        @Part("lat") lat: RequestBody,
        @Part("lon") lon: RequestBody,
        @Part image: MultipartBody.Part? = null
    ): Response<CreateLandmarkResponse>

    /**
     * Soft-deletes a landmark so it is hidden from `get_landmarks` (reversible via [restoreLandmark]).
     * Endpoint: `POST api.php?action=delete_landmark&key=...` (`application/x-www-form-urlencoded`)
     */
    @FormUrlEncoded
    @POST("api.php")
    suspend fun deleteLandmark(
        @Query("action") action: String = "delete_landmark",
        @Field("id") id: Int
    ): Response<ActionStatusResponse>

    /**
     * Restores a previously soft-deleted landmark.
     * Endpoint: `POST api.php?action=restore_landmark&key=...` (`application/x-www-form-urlencoded`)
     */
    @FormUrlEncoded
    @POST("api.php")
    suspend fun restoreLandmark(
        @Query("action") action: String = "restore_landmark",
        @Field("id") id: Int
    ): Response<ActionStatusResponse>
}

/**
 * OkHttp [Interceptor] that guarantees every outgoing API request carries `?key=<API_KEY>`.
 *
 * How it works:
 * Before OkHttp sends the request over the wire, this interceptor inspects `request.url`.
 * If the `key` query parameter is absent, it appends it cleanly using `HttpUrl.Builder`.
 */
class ApiKeyInterceptor(
    private val apiKeyProvider: () -> String
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
        val original = chain.request()
        val originalUrl = original.url

        val updatedUrl = if (originalUrl.queryParameter("key") == null) {
            originalUrl.newBuilder()
                .addQueryParameter("key", apiKeyProvider())
                .build()
        } else {
            originalUrl
        }

        val updatedRequest = original.newBuilder()
            .url(updatedUrl)
            .header("Accept", "application/json")
            .build()

        return chain.proceed(updatedRequest)
    }
}

/**
 * Factory and helper utilities for constructing [LandmarkApiService], encoding `@Multipart`
 * plain-text parts, and parsing structured HTTP error bodies (400 / 403 / 404).
 */
object LandmarkNetworkClient {

    private val sharedGson: Gson by lazy {
        GsonBuilder()
            .setLenient()
            .create()
    }

    /**
     * Builds a configured [LandmarkApiService] instance.
     * Parameters allow unit tests to inject a `MockWebServer` base URL without changing app code.
     */
    fun create(
        baseUrl: String = BuildConfig.BASE_URL,
        apiKeyProvider: () -> String = { BuildConfig.API_KEY },
        enableLogging: Boolean = BuildConfig.DEBUG
    ): LandmarkApiService {
        // Use BASIC logging in debug so URLs/HTTP codes are visible without flooding Logcat
        // with raw binary JPEG bytes during multipart uploads.
        val loggingInterceptor = HttpLoggingInterceptor().apply {
            level = if (enableLogging) {
                HttpLoggingInterceptor.Level.BASIC
            } else {
                HttpLoggingInterceptor.Level.NONE
            }
        }

        val okHttpClient = OkHttpClient.Builder()
            .addInterceptor(ApiKeyInterceptor(apiKeyProvider))
            .addInterceptor(loggingInterceptor)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()

        val normalizedBaseUrl = if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"

        return Retrofit.Builder()
            .baseUrl(normalizedBaseUrl)
            .client(okHttpClient)
            .addConverterFactory(GsonConverterFactory.create(sharedGson))
            .build()
            .create(LandmarkApiService::class.java)
    }

    /**
     * Wraps a scalar string (such as `title`, `lat`, or `lon`) as a `text/plain` [RequestBody]
     * for `@Multipart` endpoints so PHP `$_POST` receives clean, unquoted values.
     */
    fun String.toPlainTextBody(): RequestBody =
        this.toRequestBody("text/plain".toMediaType())

    /**
     * Parses Retrofit's [Response.errorBody] into a rich [ApiException] with human-readable
     * diagnostics for HTTP 403 (`invalid_or_expired_key`), 404, 400, and unexpected responses.
     */
    fun parseError(httpCode: Int, errorBody: ResponseBody?): ApiException {
        val rawBody = runCatching { errorBody?.string() }.getOrNull()
        val parsedPayload = rawBody
            ?.takeIf { it.trimStart().startsWith("{") }
            ?.let { json ->
                runCatching { sharedGson.fromJson(json, ApiErrorResponse::class.java) }.getOrNull()
            }
        val parsedErrorCode = parsedPayload?.error?.takeIf { it.isNotBlank() }
            ?: parsedPayload?.message?.takeIf { it.isNotBlank() }

        return buildApiException(httpCode = httpCode, errorCode = parsedErrorCode)
    }

    /**
     * Builds a standardized [ApiException] from an HTTP status code and optional server error token.
     */
    fun buildApiException(httpCode: Int, errorCode: String?): ApiException {
        val friendlyMessage = when {
            httpCode == 403 || errorCode == "invalid_or_expired_key" ->
                "API key rejected (HTTP 403: ${errorCode ?: "invalid_or_expired_key"}). " +
                    "Verify your student/semester key in local.properties (API_KEY=${BuildConfig.API_KEY})."
            httpCode == 404 && errorCode == "landmark_not_found" ->
                "This landmark no longer exists or was deleted on the server."
            httpCode == 404 && errorCode == "job_not_found" ->
                "Visit job was not found on the server (or belongs to a different API key)."
            httpCode == 400 ->
                "Invalid request parameters (${errorCode ?: "bad_request"})."
            !errorCode.isNullOrBlank() ->
                "Server error (HTTP $httpCode): $errorCode"
            else ->
                "Unexpected server response (HTTP $httpCode)."
        }

        return ApiException(
            httpCode = httpCode,
            errorCode = errorCode,
            message = friendlyMessage
        )
    }

    /**
     * Converts raw OkHttp/Gson exceptions into clear user-facing errors without leaking
     * cryptic parser messages (e.g., when a proxy/CDN returns HTML instead of JSON).
     */
    fun toFriendlyNetworkException(throwable: Throwable): Throwable = when (throwable) {
        is ApiException -> throwable
        is UnknownHostException -> IOException("Unable to reach server. Check your internet connection.", throwable)
        is SocketTimeoutException -> IOException("Request timed out while contacting the server.", throwable)
        is JsonParseException, is EOFException -> IOException(
            "Server returned an invalid or non-JSON response. Please retry shortly.",
            throwable
        )
        else -> throwable
    }
}
