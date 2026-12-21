package com.example.data

import com.example.BuildConfig
import com.squareup.moshi.Json
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import org.json.JSONObject
import retrofit2.HttpException
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.Headers
import retrofit2.http.PATCH
import retrofit2.http.POST
import retrofit2.http.Query

data class CatatanRequest(
  val judul: String,
  val isi: String,
  @Json(name = "user_id") val userId: String,
)

data class CatatanFullRequest(
  val judul: String,
  val isi: String,
  val kategori: String,
  val tanggal: String,
  val prioritas: String,
  val selesai: Boolean,
  @Json(name = "user_id") val userId: String,
)

data class CatatanStatusRequest(
  val selesai: Boolean,
)

data class AuthCredentialsRequest(
  val email: String,
  val password: String,
)

data class RefreshTokenRequest(
  @Json(name = "refresh_token") val refreshToken: String,
)

data class SupabaseUserDto(
  val id: String? = null,
  val email: String? = null,
)

data class SupabaseAuthResponse(
  @Json(name = "access_token") val accessToken: String? = null,
  @Json(name = "refresh_token") val refreshToken: String? = null,
  @Json(name = "token_type") val tokenType: String? = null,
  @Json(name = "expires_in") val expiresIn: Long? = null,
  val user: SupabaseUserDto? = null,
)

data class AgendaSyncResult(
  val items: List<Catatan>,
  val usedFallbackBasicColumns: Boolean = false,
)

data class AuthResult(
  val session: AuthSession?,
  val requiresEmailConfirmation: Boolean = false,
)

class SessionExpiredException(message: String) : IllegalStateException(message)

interface SupabaseAuthApi {
  @POST("auth/v1/token")
  suspend fun signInWithPassword(
    @Query("grant_type") grantType: String = "password",
    @Body body: AuthCredentialsRequest,
  ): SupabaseAuthResponse

  @POST("auth/v1/signup")
  suspend fun signUp(
    @Body body: AuthCredentialsRequest,
  ): SupabaseAuthResponse

  @POST("auth/v1/token")
  suspend fun refreshSession(
    @Query("grant_type") grantType: String = "refresh_token",
    @Body body: RefreshTokenRequest,
  ): SupabaseAuthResponse

  @GET("auth/v1/user")
  suspend fun getCurrentUser(
    @Header("Authorization") bearerToken: String,
  ): SupabaseUserDto

  @POST("auth/v1/logout")
  suspend fun signOut(
    @Header("Authorization") bearerToken: String,
  ): Response<Unit>
}

interface SupabaseAgendaApi {
  @GET("rest/v1/agenda")
  suspend fun ambilAgenda(
    @Query("user_id") userIdFilter: String,
    @Query("select") select: String = "*",
    @Query("order") order: String = "created_at.desc",
  ): List<Catatan>

  @Headers("Prefer: return=representation")
  @POST("rest/v1/agenda")
  suspend fun tambahAgenda(
    @Body body: CatatanRequest,
  ): List<Catatan>

  @Headers("Prefer: return=representation")
  @POST("rest/v1/agenda")
  suspend fun tambahAgendaLengkap(
    @Body body: CatatanFullRequest,
  ): List<Catatan>

  @Headers("Prefer: return=representation")
  @PATCH("rest/v1/agenda")
  suspend fun perbaruiAgenda(
    @Query("id") idFilter: String,
    @Query("user_id") userIdFilter: String,
    @Body body: CatatanRequest,
  ): List<Catatan>

  @Headers("Prefer: return=representation")
  @PATCH("rest/v1/agenda")
  suspend fun perbaruiAgendaLengkap(
    @Query("id") idFilter: String,
    @Query("user_id") userIdFilter: String,
    @Body body: CatatanFullRequest,
  ): List<Catatan>

  @Headers("Prefer: return=representation")
  @PATCH("rest/v1/agenda")
  suspend fun ubahStatusAgenda(
    @Query("id") idFilter: String,
    @Query("user_id") userIdFilter: String,
    @Body body: CatatanStatusRequest,
  ): List<Catatan>

  @DELETE("rest/v1/agenda")
  suspend fun hapusAgenda(
    @Query("id") idFilter: String,
    @Query("user_id") userIdFilter: String,
  ): Response<Unit>
}

class CatatanRepository(
  private val supabaseUrl: String = BuildConfig.SUPABASE_URL,
  private val supabaseAnonKey: String = BuildConfig.SUPABASE_ANON_KEY,
) {
  // Active session is kept in memory only (never logged or persisted unencrypted).
  @Volatile
  private var currentSession: AuthSession? = null

  private val moshi: Moshi by lazy {
    Moshi.Builder()
      .addLast(KotlinJsonAdapterFactory())
      .build()
  }

  private val baseLoggingInterceptor: HttpLoggingInterceptor
    get() =
      HttpLoggingInterceptor().apply {
        redactHeader("apikey")
        redactHeader("Authorization")
        level = HttpLoggingInterceptor.Level.NONE
      }

  private val authApi: SupabaseAuthApi by lazy {
    val normalizedBaseUrl = supabaseUrl.trim().trimEnd('/') + "/"
    val anonKey = supabaseAnonKey.trim()

    val apiKeyInterceptor = Interceptor { chain ->
      val request =
        chain.request().newBuilder()
          .addHeader("apikey", anonKey)
          .addHeader("Accept", "application/json")
          .addHeader("Content-Type", "application/json")
          .build()
      chain.proceed(request)
    }

    val client =
      OkHttpClient.Builder()
        .addInterceptor(apiKeyInterceptor)
        .addInterceptor(baseLoggingInterceptor)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    Retrofit.Builder()
      .baseUrl(normalizedBaseUrl)
      .client(client)
      .addConverterFactory(MoshiConverterFactory.create(moshi))
      .build()
      .create(SupabaseAuthApi::class.java)
  }

  private val api: SupabaseAgendaApi by lazy {
    val normalizedBaseUrl = supabaseUrl.trim().trimEnd('/') + "/"
    val anonKey = supabaseAnonKey.trim()

    val authorizedInterceptor = Interceptor { chain ->
      val token = currentSession?.accessToken?.trim().orEmpty()
      val requestBuilder =
        chain.request().newBuilder()
          .addHeader("apikey", anonKey)
          .addHeader("Accept", "application/json")
          .addHeader("Content-Type", "application/json")

      // Attach authenticated user's JWT as Bearer token for every protected endpoint request.
      if (token.isNotEmpty()) {
        requestBuilder.addHeader("Authorization", "Bearer $token")
      }

      chain.proceed(requestBuilder.build())
    }

    val okHttpClient =
      OkHttpClient.Builder()
        .addInterceptor(authorizedInterceptor)
        .addInterceptor(baseLoggingInterceptor)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    Retrofit.Builder()
      .baseUrl(normalizedBaseUrl)
      .client(okHttpClient)
      .addConverterFactory(MoshiConverterFactory.create(moshi))
      .build()
      .create(SupabaseAgendaApi::class.java)
  }

  private fun pastikanKonfigurasiValid() {
    val url = supabaseUrl.trim()
    val key = supabaseAnonKey.trim()
    if (
      !url.startsWith("https://") ||
      url.contains("YOUR_PROJECT_ID", ignoreCase = true) ||
      key.isBlank() ||
      key.contains("YOUR_SUPABASE_ANON_KEY", ignoreCase = true)
    ) {
      throw IllegalStateException(
        "SUPABASE_URL atau SUPABASE_ANON_KEY belum diisi. Atur melalui panel Secrets di AI Studio.",
      )
    }
  }

  private fun requireActiveSession(): AuthSession {
    val session = currentSession
    if (session == null || session.accessToken.isBlank() || session.userId.isBlank()) {
      throw SessionExpiredException("Silakan login terlebih dahulu untuk mengakses agenda.")
    }
    return session
  }

  private suspend fun toSession(response: SupabaseAuthResponse, fallbackEmail: String): AuthSession? {
    val token = response.accessToken?.trim().orEmpty()
    if (token.isEmpty()) return null

    var userId = response.user?.id?.trim().orEmpty()
    var userEmail = response.user?.email?.trim().takeUnless { it.isNullOrEmpty() } ?: fallbackEmail

    if (userId.isEmpty()) {
      try {
        val currentUser = authApi.getCurrentUser(bearerToken = "Bearer $token")
        userId = currentUser.id?.trim().orEmpty()
        userEmail = currentUser.email?.trim().takeUnless { it.isNullOrEmpty() } ?: userEmail
      } catch (_: Exception) {
        // Handled by empty userId check below.
      }
    }

    if (userId.isEmpty()) {
      throw IllegalStateException("Server autentikasi tidak mengembalikan ID pengguna.")
    }

    return AuthSession(
      accessToken = token,
      refreshToken = response.refreshToken?.trim().orEmpty(),
      userId = userId,
      userEmail = userEmail,
    )
  }

  private suspend fun <T> executeWithAuthRetry(block: suspend (AuthSession) -> T): T {
    pastikanKonfigurasiValid()
    val initialSession = requireActiveSession()
    return try {
      block(initialSession)
    } catch (e: HttpException) {
      if (e.code() == 401 && cobaPerbaruiToken()) {
        val refreshed = requireActiveSession()
        try {
          block(refreshed)
        } catch (retryError: HttpException) {
          if (retryError.code() == 401) {
            currentSession = null
            throw SessionExpiredException("Sesi login telah berakhir. Silakan login kembali.")
          }
          throw retryError
        }
      } else if (e.code() == 401) {
        val raw = extractErrorBody(e)
        if (raw.contains("JWT", ignoreCase = true) || raw.contains("token", ignoreCase = true)) {
          currentSession = null
          throw SessionExpiredException("Token tidak valid atau kedaluwarsa. Silakan login kembali.")
        }
        throw formatError(e)
      } else {
        throw e
      }
    }
  }

  private suspend fun cobaPerbaruiToken(): Boolean {
    val refresh = currentSession?.refreshToken?.trim().orEmpty()
    if (refresh.isEmpty()) return false
    return try {
      val response = authApi.refreshSession(body = RefreshTokenRequest(refreshToken = refresh))
      val renewed = toSession(response, currentSession?.userEmail.orEmpty()) ?: return false
      currentSession = renewed
      true
    } catch (_: Exception) {
      false
    }
  }

  private fun extractErrorBody(error: HttpException): String {
    return try {
      error.response()?.errorBody()?.string().orEmpty()
    } catch (_: Exception) {
      ""
    }
  }

  private fun isMissingUserIdColumnError(error: HttpException): Boolean {
    if (error.code() != 400) return false
    val raw = extractErrorBody(error)
    return raw.contains("user_id", ignoreCase = true) &&
      (raw.contains("PGRST204") ||
        raw.contains("42703") ||
        raw.contains("does not exist", ignoreCase = true) ||
        raw.contains("Could not find", ignoreCase = true))
  }

  private fun isMissingOptionalColumnError(error: HttpException): Boolean {
    if (error.code() != 400 || isMissingUserIdColumnError(error)) return false
    val raw = extractErrorBody(error)
    return raw.contains("PGRST204") ||
      raw.contains("42703") ||
      raw.contains("Could not find", ignoreCase = true) ||
      raw.contains("column", ignoreCase = true)
  }

  private fun filterOnlyOwned(items: List<Catatan>, userId: String): List<Catatan> {
    return items.filter { it.userId == userId }
  }

  private fun formatError(throwable: Throwable): IllegalStateException {
    val message =
      when (throwable) {
        is SessionExpiredException -> return throwable
        is IllegalStateException -> throwable.message ?: "Konfigurasi Supabase belum valid."
        is HttpException ->
          when {
            isMissingUserIdColumnError(throwable) ->
              "Kolom 'user_id' belum tersedia di tabel public.agenda. Jalankan SQL migrasi keamanan di Supabase terlebih dahulu."
            throwable.code() == 401 || throwable.code() == 403 ->
              "Akses ditolak (${throwable.code()}). Pastikan policy RLS berbasis auth.uid() = user_id sudah aktif di Supabase."
            throwable.code() == 404 ->
              "Tabel agenda tidak ditemukan (404). Pastikan tabel public.agenda sudah dibuat di Supabase."
            throwable.code() == 400 ->
              "Permintaan ditolak (400). Pastikan kolom agenda di Supabase sudah lengkap."
            else ->
              "Gagal menghubungi Supabase (HTTP ${throwable.code()})."
          }
        is IOException -> "Koneksi ke server Supabase gagal. Periksa jaringan internet Anda."
        else -> throwable.localizedMessage ?: "Terjadi kesalahan saat memproses data."
      }
    return IllegalStateException(message, throwable)
  }

  suspend fun login(email: String, password: String): AuthSession = withContext(Dispatchers.IO) {
    pastikanKonfigurasiValid()
    try {
      val cleanEmail = email.trim()
      val response =
        authApi.signInWithPassword(
          body = AuthCredentialsRequest(email = cleanEmail, password = password),
        )
      val session =
        toSession(response, cleanEmail)
          ?: throw IllegalStateException("Server tidak mengembalikan access token.")
      currentSession = session
      session
    } catch (e: Exception) {
      throw formatErrorAuth(e)
    }
  }

  suspend fun register(email: String, password: String): AuthResult = withContext(Dispatchers.IO) {
    pastikanKonfigurasiValid()
    try {
      val cleanEmail = email.trim()
      val response =
        authApi.signUp(
          body = AuthCredentialsRequest(email = cleanEmail, password = password),
        )
      val session = toSession(response, cleanEmail)
      if (session != null) {
        currentSession = session
        AuthResult(session = session, requiresEmailConfirmation = false)
      } else {
        AuthResult(session = null, requiresEmailConfirmation = true)
      }
    } catch (e: Exception) {
      throw formatErrorAuth(e)
    }
  }

  private fun formatErrorAuth(throwable: Throwable): IllegalStateException {
    if (throwable is IllegalStateException) return throwable
    if (throwable is IOException) {
      return IllegalStateException("Koneksi ke server autentikasi gagal. Periksa internet Anda.", throwable)
    }
    if (throwable is HttpException) {
      val raw = extractErrorBody(throwable)
      val lower = raw.lowercase()
      val msg =
        try {
          val json = JSONObject(raw)
          json.optString("error_description").ifBlank {
            json.optString("msg").ifBlank { json.optString("message") }
          }
        } catch (_: Exception) {
          ""
        }

      val friendly =
        when {
          lower.contains("invalid_credentials") || lower.contains("invalid login") ->
            "Email atau password salah."
          lower.contains("email_not_confirmed") || lower.contains("email not confirmed") ->
            "Email belum dikonfirmasi. Cek kotak masuk Anda sebelum login."
          lower.contains("user_already_exists") || lower.contains("already registered") ->
            "Email sudah terdaftar. Silakan masuk dengan akun tersebut."
          lower.contains("weak_password") || lower.contains("at least 6") ->
            "Password minimal 6 karakter."
          throwable.code() == 429 ->
            "Terlalu banyak percobaan. Tunggu sebentar lalu coba lagi."
          msg.isNotBlank() -> msg
          else -> "Autentikasi gagal (HTTP ${throwable.code()})."
        }
      return IllegalStateException(friendly, throwable)
    }
    return IllegalStateException(throwable.localizedMessage ?: "Autentikasi gagal.", throwable)
  }

  suspend fun logout() = withContext(Dispatchers.IO) {
    val token = currentSession?.accessToken?.trim().orEmpty()
    currentSession = null
    if (token.isNotEmpty()) {
      try {
        authApi.signOut(bearerToken = "Bearer $token")
      } catch (_: Exception) {
        // Local session token is already cleared.
      }
    }
  }

  suspend fun ambilSemuaCatatan(): List<Catatan> = withContext(Dispatchers.IO) {
    try {
      executeWithAuthRetry { session ->
        val rows = api.ambilAgenda(userIdFilter = "eq.${session.userId}")
        filterOnlyOwned(rows, session.userId)
      }
    } catch (e: Exception) {
      throw formatError(e)
    }
  }

  suspend fun tambahCatatanLengkap(
    judul: String,
    isi: String,
    kategori: String,
    tanggal: String,
    prioritas: String,
    selesai: Boolean = false,
  ): AgendaSyncResult = withContext(Dispatchers.IO) {
    try {
      executeWithAuthRetry { session ->
        val fullBody =
          CatatanFullRequest(
            judul = judul.trim(),
            isi = isi.trim(),
            kategori = kategori.trim().ifBlank { "Umum" },
            tanggal = tanggal.trim(),
            prioritas = prioritas.trim().ifBlank { "Sedang" },
            selesai = selesai,
            userId = session.userId,
          )
        try {
          api.tambahAgendaLengkap(fullBody)
          val rows = api.ambilAgenda(userIdFilter = "eq.${session.userId}")
          AgendaSyncResult(
            items = filterOnlyOwned(rows, session.userId),
            usedFallbackBasicColumns = false,
          )
        } catch (e: HttpException) {
          if (isMissingOptionalColumnError(e)) {
            api.tambahAgenda(
              CatatanRequest(judul = fullBody.judul, isi = fullBody.isi, userId = session.userId),
            )
            val rows = api.ambilAgenda(userIdFilter = "eq.${session.userId}")
            AgendaSyncResult(
              items = filterOnlyOwned(rows, session.userId),
              usedFallbackBasicColumns = true,
            )
          } else {
            throw e
          }
        }
      }
    } catch (e: Exception) {
      throw formatError(e)
    }
  }

  suspend fun perbaruiCatatan(
    id: String,
    judul: String,
    isi: String,
    kategori: String,
    tanggal: String,
    prioritas: String,
    selesai: Boolean,
  ): AgendaSyncResult = withContext(Dispatchers.IO) {
    try {
      executeWithAuthRetry { session ->
        val fullBody =
          CatatanFullRequest(
            judul = judul.trim(),
            isi = isi.trim(),
            kategori = kategori.trim().ifBlank { "Umum" },
            tanggal = tanggal.trim(),
            prioritas = prioritas.trim().ifBlank { "Sedang" },
            selesai = selesai,
            userId = session.userId,
          )
        val userFilter = "eq.${session.userId}"
        try {
          api.perbaruiAgendaLengkap(idFilter = "eq.$id", userIdFilter = userFilter, body = fullBody)
          val rows = api.ambilAgenda(userIdFilter = userFilter)
          AgendaSyncResult(
            items = filterOnlyOwned(rows, session.userId),
            usedFallbackBasicColumns = false,
          )
        } catch (e: HttpException) {
          if (isMissingOptionalColumnError(e)) {
            api.perbaruiAgenda(
              idFilter = "eq.$id",
              userIdFilter = userFilter,
              body = CatatanRequest(judul = fullBody.judul, isi = fullBody.isi, userId = session.userId),
            )
            val rows = api.ambilAgenda(userIdFilter = userFilter)
            AgendaSyncResult(
              items = filterOnlyOwned(rows, session.userId),
              usedFallbackBasicColumns = true,
            )
          } else {
            throw e
          }
        }
      }
    } catch (e: Exception) {
      throw formatError(e)
    }
  }

  suspend fun ubahStatusSelesai(id: String, selesai: Boolean): List<Catatan> = withContext(Dispatchers.IO) {
    try {
      executeWithAuthRetry { session ->
        val userFilter = "eq.${session.userId}"
        api.ubahStatusAgenda(
          idFilter = "eq.$id",
          userIdFilter = userFilter,
          body = CatatanStatusRequest(selesai = selesai),
        )
        val rows = api.ambilAgenda(userIdFilter = userFilter)
        filterOnlyOwned(rows, session.userId)
      }
    } catch (e: HttpException) {
      if (isMissingOptionalColumnError(e)) {
        throw IllegalStateException(
          "Kolom 'selesai' belum tersedia di Supabase. Jalankan SQL ALTER TABLE untuk mengaktifkan centang selesai.",
          e,
        )
      }
      throw formatError(e)
    } catch (e: Exception) {
      throw formatError(e)
    }
  }

  suspend fun hapusCatatan(id: String): List<Catatan> = withContext(Dispatchers.IO) {
    try {
      executeWithAuthRetry { session ->
        val userFilter = "eq.${session.userId}"
        val response = api.hapusAgenda(idFilter = "eq.$id", userIdFilter = userFilter)
        if (!response.isSuccessful) {
          throw HttpException(response)
        }
        val rows = api.ambilAgenda(userIdFilter = userFilter)
        filterOnlyOwned(rows, session.userId)
      }
    } catch (e: Exception) {
      throw formatError(e)
    }
  }
}
