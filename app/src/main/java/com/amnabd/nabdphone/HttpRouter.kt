package com.amnabd.nabdphone

import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/**
 * HTTP routing for the loopback bridge: OAuth 2.1 subset (discovery, dynamic
 * client registration, authorization-code + PKCE consent page, token issue /
 * refresh rotation, revocation) and the MCP endpoint POST /mcp.
 *
 * Pure apart from [BridgeBackend], so the full register -> authorize -> token ->
 * MCP flow is unit-testable on the JVM with a fake backend. All state changes go
 * through the backend; this class owns HTTP semantics only.
 *
 * Phase 2 binds loopback only, so the issuer is the fixed loopback URL.
 */
class HttpRouter(
    private val backend: BridgeBackend,
    private val clock: () -> Long = { System.currentTimeMillis() },
    /** Per-run secret shared with the tunnel process; null when no tunnel is configured. */
    private val proxySecret: () -> String? = { null },
    /** Verified `*.ts.net` name of this device while the tunnel is ready, else null. */
    private val trustedHost: () -> String? = { null },
    registerLimitPerMinute: Int = 5
) {
    private val registerLimiter = SlidingWindowLimiter(registerLimitPerMinute, 60_000L)

    /** Last pairing_closed log timestamp; atomic & initialized to MIN_VALUE so clock=0 still logs. */
    private val lastPairingClosedLogMs = java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE)

    /** Failures are caller-triggered without authentication; cap them so they cannot bury real history. */
    private val oauthErrorLogLimiter = SlidingWindowLimiter(10, 60_000L)

    /** What the request is allowed to assume about where it came from. */
    private class Ctx(val base: String, val external: Boolean, val origins: List<String>)

    companion object {
        const val PORT = 8765
        private const val MAX_BATCH = 20
        const val BASE_URL = "http://127.0.0.1:$PORT"
        const val MCP_URL = "$BASE_URL/mcp"

        /** Shown next to the client name on the consent page: dynamic registration is open, so the name is self-declared. */
        const val CONTROL_SCOPE_TITLE = "هذا العميل يطلب أيضاً صلاحية التحكم بالهاتف (phone:control)"
        const val CONTROL_SCOPE_DETAIL = "تشمل النقر والكتابة والتمرير وفتح التطبيقات والروابط. تبقى معطّلة ما لم تفعّل «السماح بالتحكم» داخل التطبيق، وعند تفعيله تُنفّذ مباشرة دون موافقة لكل فعل. بدون تأشير الخيار أدناه يحصل العميل على القراءة فقط."
        const val CONTROL_SCOPE_CHECKBOX = "أمنح هذا العميل صلاحية التحكم (اختياري)"

        const val UNVERIFIED_CLIENT_WARNING = "عميل غير موثّق — الاسم مُعلن من العميل نفسه"
    }

    /**
     * Forwarding headers are trusted only from the tunnel process: it must present the per-run
     * secret (constant-time compare), a verified X-Forwarded-Host and X-Forwarded-Proto: https.
     * Any proxy-style header without the secret is refused, so a local app cannot spoof an
     * "https://<fqdn>" issuer or origin.
     */
    private fun resolveContext(req: HttpRequest): Any {
        val proxied = req.headers.keys.any {
            it.equals("X-Nabd-Proxy-Auth", true) || it.equals("Forwarded", true) ||
                it.equals("X-Real-IP", true) || it.startsWith("X-Forwarded-", true)
        }
        if (!proxied) return Ctx(BASE_URL, false, allowedOrigins)
        val secret = proxySecret()
        val presented = req.header("X-Nabd-Proxy-Auth")
        if (secret.isNullOrEmpty() || presented == null || !constantTimeEquals(secret, presented)) {
            return forbidden("untrusted proxy headers")
        }
        val host = trustedHost()?.lowercase() ?: return forbidden("tunnel not ready")
        if (req.header("X-Forwarded-Host")?.trim()?.lowercase() != host) return forbidden("forwarded host mismatch")
        if (req.header("X-Forwarded-Proto")?.trim()?.lowercase() != "https") return forbidden("forwarded proto must be https")
        val base = "https://$host"
        return Ctx(base, true, listOf(base))
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        return java.security.MessageDigest.isEqual(
            md.digest(a.toByteArray(Charsets.UTF_8)),
            md.digest(b.toByteArray(Charsets.UTF_8))
        )
    }

    fun handle(req: HttpRequest): HttpResponse {
        val ctx = when (val resolved = resolveContext(req)) {
            is HttpResponse -> return resolved
            else -> resolved as Ctx
        }
        if (!ctx.external && !isAllowedHost(req.header("Host"))) {
            return HttpResponse.json(
                400,
                JSONObject().put("error", "invalid_host").put("error_description", "unexpected Host header")
            )
        }
        val path = normalizePath(req.path)
        guard(req, ctx, path)?.let { return it }
        return try {
            dispatch(req, ctx, path)
        } catch (e: Exception) {
            HttpResponse.json(
                500,
                JSONObject().put("error", "internal_error").put("error_description", "internal error")
            )
        }
    }

    /** DNS-rebinding guard: a browser always sends Host, so non-loopback names are rejected. */
    private fun isAllowedHost(host: String?): Boolean {
        if (host.isNullOrBlank()) return true // non-browser local clients may omit Host
        val value = host.trim().lowercase()
        val name = if (value.startsWith("[")) {
            val end = value.indexOf(']')
            if (end < 0) return false
            value.substring(0, end + 1)
        } else {
            value.substringBefore(':')
        }
        return name == "127.0.0.1" || name == "localhost" || name == "[::1]"
    }

    // ---------- browser-origin / content-type guards ----------

    private val allowedOrigins = listOf("http://127.0.0.1:$PORT", "http://localhost:$PORT", "http://[::1]:$PORT")

    private val jsonPaths = setOf("/mcp", "/oauth/register")
    private val formPaths = setOf("/oauth/token", "/oauth/revoke", "/oauth/authorize")

    /**
     * One coherent browser policy, matched to what actually protects each endpoint:
     * - GET discovery and GET /oauth/authorize are open to any navigation: public metadata
     *   and a consent page the user is legitimately sent to by an MCP client.
     * - POST /oauth/authorize is the only browser form, so it is the only CSRF surface:
     *   a real foreign Origin or Sec-Fetch-Site: cross-site is refused. An opaque
     *   Origin ("null", sent by in-app webviews/custom tabs that render the consent page)
     *   and this server's own loopback/Funnel origins are accepted; approval still needs
     *   the 6-digit pairing code inside its closed-by-default window.
     * - /oauth/token, /oauth/register, /oauth/revoke and /mcp are API endpoints: MCP
     *   clients (including browser-based ones) legitimately send their own Origin, and
     *   each call is already gated by a secret the caller must possess (authorization
     *   code + PKCE verifier, pairing window + rate limit, the token itself, bearer
     *   token). Refusing foreign Origins there only broke real clients.
     * - POST bodies must declare the matching media type, so a cross-site form or
     *   fetch(..., {body}) with text/plain cannot reach the JSON/form parsers.
     */
    /**
     * Tolerate the path spellings real MCP/OAuth clients build, without opening new routes:
     * a trailing slash on any known endpoint, RFC 9728/8414 discovery with the resource path
     * appended (/.well-known/oauth-protected-resource/mcp), and OAuth paths prefixed with the
     * resource path (/mcp/oauth/token). Normalization runs before the guards, so an alias
     * gets exactly the origin/content-type checks of its canonical path. Anything else is
     * returned unchanged and still 404s in dispatch.
     */
    internal fun normalizePath(raw: String): String {
        var path = raw.trimEnd('/')
        if (path.isEmpty()) path = "/"
        path = when (path) {
            "/.well-known/oauth-protected-resource/mcp" -> "/.well-known/oauth-protected-resource"
            "/.well-known/oauth-authorization-server/mcp" -> "/.well-known/oauth-authorization-server"
            else -> path
        }
        if (path.startsWith("/mcp/oauth/") || path.startsWith("/mcp/.well-known/")) {
            path = path.removePrefix("/mcp")
        }
        return path
    }

    private fun guard(req: HttpRequest, ctx: Ctx, path: String): HttpResponse? {
        val consentSubmit = path == "/oauth/authorize" && req.method == "POST"
        if (consentSubmit) {
            val origin = req.header("Origin")?.trim()
            // Own origins on either surface (loopback page, Funnel page) plus the opaque
            // "null" origin webviews send; any other real origin is a foreign form post.
            val ownOrigins = allowedOrigins + ctx.origins
            if (!origin.isNullOrEmpty() && !origin.equals("null", ignoreCase = true) &&
                ownOrigins.none { it.equals(origin, ignoreCase = true) }
            ) {
                return forbidden("origin not allowed")
            }
            if (req.header("Sec-Fetch-Site")?.trim()?.equals("cross-site", ignoreCase = true) == true) {
                return forbidden("cross-site request refused")
            }
        }
        if (req.method == "POST") {
            val allowed = when (path) {
                in jsonPaths -> "application/json"
                in formPaths -> "application/x-www-form-urlencoded"
                else -> null
            }
            if (allowed != null) {
                val type = req.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
                if (type != allowed) {
                    return HttpResponse.json(
                        415,
                        JSONObject().put("error", "invalid_request")
                            .put("error_description", "Content-Type must be $allowed")
                    )
                }
            }
        }
        return null
    }

    private fun forbidden(description: String): HttpResponse = HttpResponse.json(
        403,
        JSONObject().put("error", "access_denied").put("error_description", description)
    )

    private fun dispatch(req: HttpRequest, ctx: Ctx, path: String): HttpResponse {
        if (req.malformed) {
            return HttpResponse.json(
                400,
                JSONObject().put("error", "invalid_request").put("error_description", "malformed request body")
            )
        }
        if (req.bodyTooLarge) {
            return HttpResponse.json(
                413,
                JSONObject().put("error", "invalid_request").put("error_description", "request body too large")
            )
        }
        // Registration and the consent page exist only while the user has opened the pairing window.
        if ((path == "/oauth/register" || path == "/oauth/authorize") && !backend.isPairingWindowOpen(clock())) {
            logPairingClosed(path)
            return HttpResponse.json(
                403,
                JSONObject().put("error", "pairing_closed")
                    .put("error_description", "pairing window is closed; open it in the NabdPhone app")
            )
        }
        return when (path) {
            "/.well-known/oauth-authorization-server" ->
                if (req.method == "GET") discovery(ctx) else methodNotAllowed("GET")

            "/.well-known/oauth-protected-resource" ->
                if (req.method == "GET") protectedResource(ctx) else methodNotAllowed("GET")

            "/oauth/register" ->
                if (req.method == "POST") register(req) else methodNotAllowed("POST")

            "/oauth/authorize" -> when (req.method) {
                "GET" -> authorizeGet(req.query)
                "POST" -> authorizePost(HttpCore.parseForm(req.bodyText()))
                else -> methodNotAllowed("GET, POST")
            }

            "/oauth/token" ->
                if (req.method == "POST") token(req) else methodNotAllowed("POST")

            "/oauth/revoke" ->
                if (req.method == "POST") revoke(req) else methodNotAllowed("POST")

            "/mcp" -> when (req.method) {
                "POST" -> mcp(req, ctx)
                else -> methodNotAllowed("POST")
            }

            else -> HttpResponse.json(
                404,
                JSONObject().put("error", "not_found").put("error_description", "unknown path")
            )
        }
    }

    // ---------- discovery / registration ----------

    private fun discovery(ctx: Ctx): HttpResponse {
        val body = JSONObject()
            .put("issuer", ctx.base)
            .put("authorization_endpoint", "${ctx.base}/oauth/authorize")
            .put("token_endpoint", "${ctx.base}/oauth/token")
            .put("registration_endpoint", "${ctx.base}/oauth/register")
            .put("revocation_endpoint", "${ctx.base}/oauth/revoke")
            .put("response_types_supported", jsonArray(listOf("code")))
            .put("grant_types_supported", jsonArray(listOf("authorization_code", "refresh_token")))
            .put("scopes_supported", jsonArray(listOf(Scope.READ, Scope.CONTROL)))
            .put("code_challenge_methods_supported", jsonArray(listOf("S256")))
            .put(
                "token_endpoint_auth_methods_supported",
                // "none" = public client with mandatory PKCE; many MCP clients implement only that.
                jsonArray(OAuthStore.SUPPORTED_AUTH_METHODS)
            )
            .put(
                "revocation_endpoint_auth_methods_supported",
                jsonArray(OAuthStore.SUPPORTED_AUTH_METHODS)
            )
        return HttpResponse.json(200, body, mapOf("Cache-Control" to "no-store"))
    }

    private fun protectedResource(ctx: Ctx): HttpResponse {
        val body = JSONObject()
            .put("resource", "${ctx.base}/mcp")
            .put("authorization_servers", jsonArray(listOf(ctx.base)))
            .put("scopes_supported", jsonArray(listOf(Scope.READ, Scope.CONTROL)))
            .put("bearer_methods_supported", jsonArray(listOf("header")))
        return HttpResponse.json(200, body, mapOf("Cache-Control" to "no-store"))
    }

    private fun register(req: HttpRequest): HttpResponse {
        if (!registerLimiter.tryAcquire(clock())) {
            logOAuth("oauth_register", "", "error:temporarily_unavailable")
            return HttpResponse.json(
                429,
                JSONObject().put("error", "temporarily_unavailable").put("error_description", "too many registrations"),
                mapOf("Retry-After" to ((registerLimiter.retryAfterMs(clock()) + 999) / 1000).coerceAtLeast(1).toString())
            )
        }
        val json = try {
            JSONObject(req.bodyText())
        } catch (e: Exception) {
            logOAuth("oauth_register", "", "error:invalid_client_metadata")
            return oauthError(400, "invalid_client_metadata", "request body must be a JSON object")
        }
        // Bounds are checked before anything is copied, so an oversized request cannot allocate or loop much.
        val name = ClientMetadataLimits.cleanName(json.optString("client_name", "")).ifBlank { "MCP client" }
        // Android org.json turns explicit JSON null into literal "null"; normalize safely.
        val safeName = if (json.isNull("client_name")) "MCP client" else name
        val redirectArr = json.optJSONArray("redirect_uris")
        if (redirectArr == null) {
            logOAuth("oauth_register", safeName, "error:invalid_redirect_uri")
            return oauthError(400, "invalid_redirect_uri", "redirect_uris is required")
        }
        ClientMetadataLimits.violation(name, redirectArr.length())?.let {
            logOAuth("oauth_register", safeName, "error:invalid_client_metadata")
            return oauthError(400, "invalid_client_metadata", it)
        }
        val redirectUris = mutableListOf<String>()
        for (i in 0 until redirectArr.length()) redirectUris.add(redirectArr.optString(i))
        val scope = json.optString("scope", "").ifBlank { null }
        val safeScope = if (json.isNull("scope")) null else scope
        // Honor the method the client asked for ("none" = public client + PKCE). Issuing a secret
        // to a client that will never present it broke pairing after consent, invisibly.
        val authMethod = if (json.isNull("token_endpoint_auth_method")) null
        else json.optString("token_endpoint_auth_method", "").ifBlank { null }

        return when (val outcome = backend.registerClient(safeName, redirectUris, safeScope, clock(), authMethod)) {
            is RegisterOutcome.Success -> {
                logOAuth("oauth_register", outcome.client.name, "ok:${outcome.tokenEndpointAuthMethod}")
                val body = JSONObject()
                    .put("client_id", outcome.client.clientId)
                    .put("client_id_issued_at", outcome.client.createdAtMs / 1000L)
                    .put("client_name", outcome.client.name)
                    .put("redirect_uris", jsonArray(outcome.client.redirectUris))
                    .put("grant_types", jsonArray(listOf("authorization_code", "refresh_token")))
                    .put("response_types", jsonArray(listOf("code")))
                    .put("scope", outcome.client.scope)
                    .put("token_endpoint_auth_method", outcome.tokenEndpointAuthMethod)
                // RFC 7591 §3.2.1: omit client_secret for public clients; include client_secret_expires_at=0 when issued.
                outcome.clientSecret?.let {
                    body.put("client_secret", it)
                    body.put("client_secret_expires_at", 0)
                }
                HttpResponse.json(201, body, mapOf("Cache-Control" to "no-store"))
            }
            is RegisterOutcome.Failure -> {
                logOAuth("oauth_register", name, "error:${outcome.error}")
                oauthError(400, outcome.error, outcome.description)
            }
        }
    }

    // ---------- authorize (consent page) ----------

    private sealed interface AuthorizeCheck {
        data class Ok(
            val client: ClientRecord,
            val redirectUri: String,
            val scope: String,
            val state: String?,
            val codeChallenge: String
        ) : AuthorizeCheck

        /** Client/redirect not trusted: never redirect, show an error page. */
        data class PageError(val status: Int, val description: String) : AuthorizeCheck

        /** Redirect target is trusted: report the OAuth error by redirect. */
        data class RedirectError(
            val redirectUri: String,
            val error: String,
            val description: String,
            val state: String?
        ) : AuthorizeCheck
    }

    private fun validateAuthorize(params: Map<String, String>): AuthorizeCheck {
        val clientId = params["client_id"].orEmpty()
        val redirectUri = params["redirect_uri"].orEmpty()
        val state = params["state"]?.takeIf { it.isNotEmpty() }
        if (clientId.isBlank() || redirectUri.isBlank()) {
            return AuthorizeCheck.PageError(400, "client_id and redirect_uri are required")
        }
        val client = backend.listClients().firstOrNull { it.clientId == clientId }
            ?: return AuthorizeCheck.PageError(400, "unknown client")
        if (redirectUri !in client.redirectUris) {
            // Never redirect to an unregistered URI (open-redirector protection).
            return AuthorizeCheck.PageError(400, "redirect_uri is not registered for this client")
        }
        if (params["response_type"].orEmpty() != "code") {
            return AuthorizeCheck.RedirectError(redirectUri, "unsupported_response_type", "only response_type=code is supported", state)
        }
        val requestedScopes = Scope.parse(params["scope"].orEmpty())
        val effectiveScopes = Scope.withRead(requestedScopes)
        Scope.validate(effectiveScopes)?.let {
            return AuthorizeCheck.RedirectError(redirectUri, it, "unsupported scope", state)
        }
        val registered = Scope.parse(client.scope)
        if (effectiveScopes.any { it !in registered }) {
            return AuthorizeCheck.RedirectError(redirectUri, "invalid_scope", "scope exceeds the scope the client registered", state)
        }
        if (params["code_challenge_method"].orEmpty() != "S256") {
            return AuthorizeCheck.RedirectError(redirectUri, "invalid_request", "code_challenge_method must be S256", state)
        }
        val challenge = params["code_challenge"].orEmpty()
        if (!OAuthStore.isValidCodeChallenge(challenge)) {
            return AuthorizeCheck.RedirectError(redirectUri, "invalid_request", "code_challenge must be S256 (43-128 base64url chars)", state)
        }
        return AuthorizeCheck.Ok(client, redirectUri, effectiveScopes.joinToString(" "), state, challenge)
    }

    private fun authorizeGet(params: Map<String, String>): HttpResponse =
        when (val check = validateAuthorize(params)) {
            is AuthorizeCheck.PageError -> htmlError(check.status, check.description)
            is AuthorizeCheck.RedirectError -> redirectError(check)
            is AuthorizeCheck.Ok -> consentResponse(200, check, null)
        }

    private fun authorizePost(form: Map<String, String>): HttpResponse {
        val check = validateAuthorize(form)
        if (check is AuthorizeCheck.PageError) {
            logOAuth("oauth_authorize", shortClientId(form["client_id"]), "error:invalid_request")
            return htmlError(check.status, check.description)
        }
        if (check is AuthorizeCheck.RedirectError) {
            logOAuth("oauth_authorize", shortClientId(form["client_id"]), "error:${check.error}")
            return redirectError(check)
        }
        val ok = check as AuthorizeCheck.Ok

        if (form["action"] == "deny") {
            logOAuth("oauth_authorize", ok.client.name, "error:access_denied")
            return redirectError(
                AuthorizeCheck.RedirectError(ok.redirectUri, "access_denied", "user denied the request", ok.state)
            )
        }

        // phone:control is granted only when it was requested AND the person ticked the separate box.
        val wantsControl = Scope.CONTROL in Scope.parse(ok.scope) && form["grant_control"] == "1"
        val granted = Scope.parse(ok.scope).filter { it != Scope.CONTROL || wantsControl }.joinToString(" ")
        // Pairing check + claim + code creation are ONE atomic backend step, bound to the live
        // pairing session: «رمز جديد» / Pause / Revoke All cannot slip between check and creation.
        val approval = backend.approvePairingAndCreateCode(
            form["pairing_code"].orEmpty(), ok.client.clientId, ok.redirectUri, granted, ok.codeChallenge, clock()
        )
        if (approval is PairingApproval.Created) {
            return when (val created = approval.outcome) {
                is CreateCodeOutcome.Success -> {
                    // Consent approved and a code issued. The pairing code/window stay alive
                    // until the token exchange succeeds (exchange + completion are atomic in
                    // the backend), so a client that fails there can retry instead of
                    // hitting pairing_closed.
                    logOAuth("oauth_authorize", ok.client.name, "ok")
                    val params = LinkedHashMap<String, String?>()
                    params["code"] = created.code
                    params["state"] = ok.state
                    redirectResponse(ok.redirectUri, params)
                }
                is CreateCodeOutcome.Failure -> {
                    logOAuth("oauth_authorize", ok.client.name, "error:${created.error}")
                    redirectError(
                        AuthorizeCheck.RedirectError(ok.redirectUri, created.error, created.description, ok.state)
                    )
                }
            }
        }
        return when (val pairing = (approval as PairingApproval.Refused).check) {
            is PairingCheck.Locked -> {
                logOAuth("oauth_authorize", ok.client.name, "error:pairing_locked")
                val retrySeconds = ((pairing.retryAfterMs + 999) / 1000).coerceAtLeast(1)
                htmlPage(
                    429,
                    errorPage("تم إيقاف محاولات الاقتران مؤقتًا", "عدد كبير من المحاولات الفاشلة. حاول بعد قليل."),
                    mapOf("Retry-After" to retrySeconds.toString())
                )
            }
            is PairingCheck.Unavailable -> {
                logOAuth("oauth_authorize", ok.client.name, "error:pairing_unavailable")
                consentResponse(403, ok, "لا يوجد رمز اقتران صالح أو تعذّرت قراءته. اضغط «رمز جديد» في التطبيق ثم أعد المحاولة.")
            }
            is PairingCheck.Expired -> {
                logOAuth("oauth_authorize", ok.client.name, "error:pairing_expired")
                consentResponse(403, ok, "انتهت صلاحية رمز الاقتران أو استُهلك. ولّد رمزاً جديداً من التطبيق ثم أعد المحاولة.")
            }
            is PairingCheck.Conflict -> {
                logOAuth("oauth_authorize", ok.client.name, "error:pairing_conflict")
                consentResponse(403, ok, "هذا الرمز محجوز لعميل آخر بدأ الاقتران. أكمل الربط من العميل الأول، أو ولّد رمزاً جديداً من التطبيق.")
            }
            is PairingCheck.StorageFailed -> {
                logOAuth("oauth_authorize", ok.client.name, "error:pairing_storage_failed")
                consentResponse(503, ok, "تعذّر حفظ حالة الاقتران على الهاتف، فلم يُرسَل أي شيء. أعد المحاولة، أو ولّد رمزاً جديداً من التطبيق.")
            }
            is PairingCheck.Invalid -> {
                logOAuth("oauth_authorize", ok.client.name, "error:pairing_invalid")
                consentResponse(403, ok, "رمز الاقتران غير صحيح. لم يُرسَل أي شيء. أعد إدخال الرمز من الهاتف.")
            }
            is PairingCheck.Ok -> error("unreachable: Ok approval returns Created")
        }
    }

    private fun consentPage(check: AuthorizeCheck.Ok, errorMessage: String?): String {
        val html = StringBuilder()
        html.append("<!DOCTYPE html><html lang=\"ar\" dir=\"rtl\"><head><meta charset=\"utf-8\">")
        html.append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
        html.append("<title>NabdPhone — موافقة الاقتران</title></head>")
        html.append("<body style=\"font-family:sans-serif;margin:24px;color:#17251d;background:#f3ede0;\">")
        html.append("<h1>ربط عميل MCP بهذا الهاتف</h1>")
        val asksControl = Scope.CONTROL in Scope.parse(check.scope)
        html.append(
            if (asksControl) "<p>يطلب العميل التالي القراءة من هذا الهاتف والتحكم به:</p>"
            else "<p>يطلب العميل التالي الوصول للقراءة فقط من هذا الهاتف:</p>"
        )
        html.append("<p><strong>").append(escapeHtml(check.client.name)).append("</strong> ")
        html.append("(").append(escapeHtml(check.client.clientId)).append(")</p>")
        html.append("<p style=\"color:#9b2226;font-weight:bold;\">").append(escapeHtml(UNVERIFIED_CLIENT_WARNING)).append("</p>")
        html.append("<p>النطاق المطلوب: <code>").append(escapeHtml(check.scope)).append("</code>")
        html.append(" — القراءة تشمل حالة الهاتف وشجرة الشاشة ولقطات الشاشة وقائمة التطبيقات. ")
        html.append(if (asksControl) "صلاحية التحكم اختيارية وموضحة أدناه.</p>" else "لا يتضمن هذا الطلب أي تحكم بالهاتف.</p>")
        html.append("<p>إعادة التوجيه إلى: <code>").append(escapeHtml(check.redirectUri)).append("</code></p>")
        if (errorMessage != null) {
            html.append("<p style=\"color:#9b2226;font-weight:bold;\">").append(escapeHtml(errorMessage)).append("</p>")
        }
        html.append("<form method=\"post\" action=\"/oauth/authorize\">")
        if (asksControl) {
            html.append("<div style=\"border:2px solid #9b2226;border-radius:8px;padding:12px;margin:12px 0;\">")
            html.append("<p><strong>").append(escapeHtml(CONTROL_SCOPE_TITLE)).append("</strong></p>")
            html.append("<p>").append(escapeHtml(CONTROL_SCOPE_DETAIL)).append("</p>")
            html.append("<p><label><input type=\"checkbox\" name=\"grant_control\" value=\"1\"> ")
            html.append(escapeHtml(CONTROL_SCOPE_CHECKBOX)).append("</label></p></div>")
        }
        appendHidden(html, "client_id", check.client.clientId)
        appendHidden(html, "redirect_uri", check.redirectUri)
        appendHidden(html, "response_type", "code")
        appendHidden(html, "scope", check.scope)
        appendHidden(html, "code_challenge", check.codeChallenge)
        appendHidden(html, "code_challenge_method", "S256")
        check.state?.let { appendHidden(html, "state", it) }
        html.append("<p><label for=\"pairing_code\">رمز الاقتران (من شاشة الهاتف، ٦ أرقام)</label></p>")
        html.append(
            "<p><input id=\"pairing_code\" name=\"pairing_code\" type=\"text\" inputmode=\"numeric\" " +
                "autocomplete=\"off\" autocapitalize=\"off\" spellcheck=\"false\" required " +
                "style=\"font-size:24px;letter-spacing:4px;direction:ltr;text-align:center;padding:10px;\" dir=\"ltr\"></p>"
        )
        html.append("<p><button type=\"submit\" name=\"action\" value=\"approve\" ")
        html.append("style=\"font-size:18px;padding:12px 20px;\">موافقة وربط</button> ")
        html.append("<button type=\"submit\" name=\"action\" value=\"deny\" formnovalidate ")
        html.append("style=\"font-size:18px;padding:12px 20px;\">رفض</button></p>")
        html.append("</form>")
        html.append("<p>لا تشارك رمز الاقتران أو الرموز في المحادثات. أدخله هنا على صفحة هذا الهاتف فقط.</p>")
        html.append("</body></html>")
        return html.toString()
    }

    private fun consentResponse(status: Int, ok: AuthorizeCheck.Ok, errorMessage: String?): HttpResponse =
        htmlPage(status, consentPage(ok, errorMessage), formActionOrigin = cspOrigin(ok.redirectUri))

    /**
     * Origin (scheme://host[:port]) of an already-validated redirect_uri, for the consent page
     * CSP form-action. Chromium applies form-action to the 302 that follows the form POST, so the
     * redirect target must be allowed. Anything outside a strict character set yields null
     * (no extra origin), which also rules out header/CSP injection.
     */
    internal fun cspOrigin(redirectUri: String): String? {
        val u = try { java.net.URI(redirectUri) } catch (e: Exception) { return null }
        val scheme = u.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = u.host ?: return null
        val origin = "$scheme://$host" + if (u.port != -1) ":${u.port}" else ""
        return if (Regex("https?://[A-Za-z0-9.\\-\\[\\]:]+").matches(origin)) origin else null
    }

    private fun appendHidden(html: StringBuilder, name: String, value: String) {
        html.append("<input type=\"hidden\" name=\"").append(escapeHtml(name))
            .append("\" value=\"").append(escapeHtml(value)).append("\">")
    }

    private fun errorPage(title: String, description: String): String =
        "<!DOCTYPE html><html lang=\"ar\" dir=\"rtl\"><head><meta charset=\"utf-8\"><title>" +
            escapeHtml(title) + "</title></head><body style=\"font-family:sans-serif;margin:24px;color:#17251d;background:#f3ede0;\">" +
            "<h1>" + escapeHtml(title) + "</h1><p>" + escapeHtml(description) + "</p></body></html>"

    private fun htmlError(status: Int, description: String): HttpResponse =
        htmlPage(status, errorPage("خطأ في الاقتران", description))

    /** Consent/error pages are never frameable (clickjacking defense) and load nothing external. */
    private fun htmlPage(status: Int, html: String, headers: Map<String, String> = emptyMap(), formActionOrigin: String? = null): HttpResponse =
        HttpResponse.html(
            status,
            html,
            mapOf(
                "X-Frame-Options" to "DENY",
                "Cache-Control" to "no-store",
                "Referrer-Policy" to "no-referrer",
                "Content-Security-Policy" to
                    "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'" + (formActionOrigin?.let { " $it" } ?: "") + "; frame-ancestors 'none'"
            ) + headers
        )

    // ---------- token / revoke ----------

    private fun token(req: HttpRequest): HttpResponse {
        val form = HttpCore.parseForm(req.bodyText())
        val (clientId, clientSecret, clientAuthMethod) = clientAuth(req, form)
        val noStore = mapOf("Cache-Control" to "no-store", "Pragma" to "no-cache")

        return when (form["grant_type"].orEmpty()) {
            "authorization_code" -> {
                // Exchange and pairing completion are one atomic backend step: a second
                // concurrent exchange cannot slip in before pending codes are invalidated.
                val outcome = backend.exchangeAuthorizationCodeAndCompletePairing(
                    code = form["code"].orEmpty(),
                    clientId = clientId,
                    redirectUri = form["redirect_uri"],
                    codeVerifier = form["code_verifier"],
                    clientSecret = clientSecret,
                    nowMs = clock(),
                    clientAuthMethod = clientAuthMethod
                )
                when (outcome) {
                    is TokenOutcome.Success ->
                        logOAuth("oauth_token", clientLabel(outcome.clientId), "ok:authorization_code")
                    is TokenOutcome.Failure ->
                        logOAuth("oauth_token", clientLabel(clientId), "error:${outcome.error}")
                }
                tokenResponse(outcome, noStore)
            }
            "refresh_token" -> {
                val outcome = backend.rotateRefreshToken(
                    refreshToken = form["refresh_token"].orEmpty(),
                    clientId = clientId,
                    clientSecret = clientSecret,
                    nowMs = clock(),
                    clientAuthMethod = clientAuthMethod
                )
                when (outcome) {
                    is TokenOutcome.Success ->
                        logOAuth("oauth_token", clientLabel(outcome.clientId), "ok:refresh_token")
                    is TokenOutcome.Failure ->
                        logOAuth("oauth_token", clientLabel(clientId), "error:${outcome.error}")
                }
                tokenResponse(outcome, noStore)
            }
            "" -> {
                logOAuth("oauth_token", clientLabel(clientId), "error:invalid_request")
                oauthError(400, "invalid_request", "grant_type is required", noStore)
            }
            else -> {
                logOAuth("oauth_token", clientLabel(clientId), "error:unsupported_grant_type")
                oauthError(400, "unsupported_grant_type", "unsupported grant_type", noStore)
            }
        }
    }

    private fun tokenResponse(outcome: TokenOutcome, headers: Map<String, String>): HttpResponse =
        when (outcome) {
            is TokenOutcome.Success -> {
                val body = JSONObject()
                    .put("access_token", outcome.accessToken)
                    .put("token_type", "Bearer")
                    .put("expires_in", outcome.expiresInSeconds)
                    .put("refresh_token", outcome.refreshToken)
                    .put("scope", outcome.scope)
                HttpResponse.json(200, body, headers)
            }
            is TokenOutcome.Failure -> {
                val status = if (outcome.error == "invalid_client") 401 else 400
                val extra = if (status == 401) headers + ("WWW-Authenticate" to "Basic realm=\"nabdphone\"") else headers
                oauthError(status, outcome.error, outcome.description, extra)
            }
        }

    private fun revoke(req: HttpRequest): HttpResponse {
        val form = HttpCore.parseForm(req.bodyText())
        val (clientId, clientSecret, clientAuthMethod) = clientAuth(req, form)
        backend.revokeToken(form["token"].orEmpty(), clientId, clientSecret, clientAuthMethod)
        // RFC 7009: 200 even for unknown tokens.
        return HttpResponse.empty(200, mapOf("Cache-Control" to "no-store", "Pragma" to "no-cache"))
    }

    /**
     * How the client actually authenticated, as (clientId, secret, method): HTTP Basic header
     * is "client_secret_basic" even with an empty password, a form secret is
     * "client_secret_post", and a bare client_id is "none". The store enforces that this
     * equals the method the client registered with.
     */
    private fun clientAuth(req: HttpRequest, form: Map<String, String>): Triple<String?, String?, String> {
        val header = req.header("Authorization").orEmpty()
        if (header.startsWith("Basic ", ignoreCase = true)) {
            val encoded = header.substring(6).trim()
            try {
                var padded = encoded
                while (padded.length % 4 != 0) padded += "="
                val decoded = String(Base64.getDecoder().decode(padded), Charsets.UTF_8)
                val idx = decoded.indexOf(':')
                if (idx >= 0) {
                    return Triple(
                        HttpCore.decodeParameter(decoded.substring(0, idx)),
                        HttpCore.decodeParameter(decoded.substring(idx + 1)),
                        "client_secret_basic"
                    )
                }
            } catch (e: Exception) {
                return Triple(null, null, "client_secret_basic")
            }
            return Triple(null, null, "client_secret_basic")
        }
        val secret = form["client_secret"]
        return Triple(
            form["client_id"], secret,
            if (secret.isNullOrBlank()) "none" else "client_secret_post"
        )
    }

    // ---------- MCP endpoint ----------

    private fun mcp(req: HttpRequest, ctx: Ctx): HttpResponse {
        val token = bearerToken(req)
        val valid = token?.let { backend.validateAccessToken(it, clock()) }
        if (token.isNullOrBlank() || valid !is AccessOutcome.Valid) {
            val id = extractJsonRpcId(req.bodyText())
            val reason = if (valid is AccessOutcome.Invalid) valid.reason else "missing_token"
            // MCP 2025-06-18 / RFC 9728: point the client at the protected-resource metadata. A request
            // with no credentials gets the bare challenge; a bad credential also names the error.
            val metadata = "resource_metadata=\"${ctx.base}/.well-known/oauth-protected-resource\""
            val www = if (token.isNullOrBlank()) "Bearer realm=\"nabdphone\", $metadata"
            else "Bearer realm=\"nabdphone\", $metadata, error=\"invalid_token\", error_description=\"$reason\""
            return HttpResponse.json(
                401,
                JsonRpc.error(id, -32001, "unauthorized: $reason"),
                mapOf("WWW-Authenticate" to www)
            )
        }
        // Validation succeeded: this, and only this, marks the request authenticated.
        req.authenticated = true
        val clientId = valid.clientId
        val scopes = Scope.parse(valid.scope).toSet()
        val text = req.bodyText().trim()
        if (text.isEmpty()) {
            return HttpResponse.json(400, JsonRpc.error(null, JsonRpc.PARSE_ERROR, "Parse error"))
        }
        if (text.startsWith("[")) {
            val arr = try {
                JSONArray(text)
            } catch (e: Exception) {
                return HttpResponse.json(400, JsonRpc.error(null, JsonRpc.PARSE_ERROR, "Parse error"))
            }
            if (arr.length() == 0) {
                return HttpResponse.json(400, JsonRpc.error(null, JsonRpc.INVALID_REQUEST, "Invalid Request"))
            }
            if (arr.length() > MAX_BATCH) {
                return HttpResponse.json(400, JsonRpc.error(null, JsonRpc.INVALID_REQUEST, "batch too large"))
            }
            val responses = JSONArray()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i)
                val outcome = if (item == null) {
                    McpProtocol.Outcome(400, JsonRpc.error(null, JsonRpc.INVALID_REQUEST, "Invalid Request"))
                } else if (backend.validateAccessToken(token, clock()) !is AccessOutcome.Valid) {
                    // Revoke All or expiry during a batch stops the remaining calls.
                    McpProtocol.Outcome(
                        401,
                        if (item.has("id")) JsonRpc.error(item.opt("id"), -32001, "unauthorized") else null
                    )
                } else {
                    McpProtocol.handleObject(item, clientId, backend, scopes)
                }
                outcome.json?.let { responses.put(it) }
            }
            if (responses.length() == 0) return HttpResponse.empty(202)
            return HttpResponse(200, responses.toString(), "application/json")
        }
        val outcome = McpProtocol.handleText(text, clientId, backend, scopes)
        val json = outcome.json ?: return HttpResponse.empty(202)
        return HttpResponse.json(outcome.httpStatus, json)
    }

    private fun bearerToken(req: HttpRequest): String? {
        val header = req.header("Authorization")?.trim().orEmpty()
        if (header.isBlank()) return null
        val parts = header.split(Regex("\\s+"), limit = 2)
        if (parts.size != 2) return null
        if (!parts[0].equals("Bearer", ignoreCase = true)) return null
        return parts[1].trim().takeIf { it.isNotEmpty() }
    }

    private fun extractJsonRpcId(body: String): Any? {
        return try {
            val obj = JSONObject(body)
            if (obj.has("id") && !obj.isNull("id")) obj.opt("id") else null
        } catch (e: Exception) {
            null
        }
    }

    // ---------- OAuth event log ----------

    /**
     * One operation-log line per OAuth outcome, so a failed pairing is diagnosable from the
     * السجل tab instead of invisible. Only the event, a client name/short id and the OAuth
     * error code are logged — never secrets, codes, tokens or the pairing code. The log
     * format itself strips control characters and bounds every field.
     */
    private fun logOAuth(event: String, client: String, result: String) {
        // Successes are always recorded; only caller-triggered failures are rate-capped.
        if (result.startsWith("error:") && !oauthErrorLogLimiter.tryAcquire(clock())) return
        writeOAuthLog(event, client, result)
    }

    private fun writeOAuthLog(event: String, client: String, result: String) {
        try {
            backend.logOperation(event, client, result)
        } catch (_: Exception) {
            // Logging must never break the OAuth flow it describes.
        }
    }

    /** pairing_closed is the default state of a public surface; log at most one line a minute. */
    private fun logPairingClosed(path: String) {
        val now = clock()
        while (true) {
            val prev = lastPairingClosedLogMs.get()
            if (prev != Long.MIN_VALUE && now >= prev && now - prev < 60_000L) return
            if (lastPairingClosedLogMs.compareAndSet(prev, now)) break
        }
        // Already throttled to 1/min; bypass oauthErrorLogLimiter so token-error bursts cannot starve it.
        writeOAuthLog(if (path == "/oauth/register") "oauth_register" else "oauth_authorize", "", "error:pairing_closed")
    }

    /** Registered client name when known, else a short id prefix — never throws into OAuth responses. */
    private fun clientLabel(clientId: String?): String {
        if (clientId.isNullOrBlank()) return ""
        return try {
            backend.listClients().firstOrNull { it.clientId == clientId }?.name ?: shortClientId(clientId)
        } catch (_: Exception) {
            shortClientId(clientId)
        }
    }

    private fun shortClientId(clientId: String?): String = clientId.orEmpty().take(8)

    // ---------- helpers ----------

    private fun redirectError(error: AuthorizeCheck.RedirectError): HttpResponse {
        val params = LinkedHashMap<String, String?>()
        params["error"] = error.error
        if (error.description.isNotBlank()) params["error_description"] = error.description
        params["state"] = error.state
        return redirectResponse(error.redirectUri, params)
    }

    private fun redirectResponse(base: String, params: Map<String, String?>): HttpResponse {
        val separator = if (base.contains('?')) "&" else "?"
        val query = params.entries
            .filter { it.value != null }
            .joinToString("&") { (k, v) -> "${HttpCore.encodeParameter(k)}=${HttpCore.encodeParameter(v.orEmpty())}" }
        val location = if (query.isEmpty()) base else base + separator + query
        val extraHeaders = mapOf(
            "Location" to location,
            "Cache-Control" to "no-store",
            "Content-Security-Policy" to "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'"
        )
        return HttpResponse.empty(302, extraHeaders)
    }

    private fun oauthError(
        status: Int,
        error: String,
        description: String,
        headers: Map<String, String> = emptyMap()
    ): HttpResponse = HttpResponse.json(
        status,
        JSONObject().put("error", error).put("error_description", description),
        headers
    )

    private fun methodNotAllowed(allow: String): HttpResponse = HttpResponse.json(
        405,
        JSONObject().put("error", "invalid_request").put("error_description", "method not allowed"),
        mapOf("Allow" to allow)
    )

    private fun jsonArray(items: List<String>): JSONArray {
        val arr = JSONArray()
        for (item in items) arr.put(item)
        return arr
    }
}

private fun escapeHtml(value: String): String {
    val out = StringBuilder()
    for (c in value) {
        when (c) {
            '&' -> out.append("&amp;")
            '<' -> out.append("&lt;")
            '>' -> out.append("&gt;")
            '"' -> out.append("&quot;")
            '\'' -> out.append("&#39;")
            else -> out.append(c)
        }
    }
    return out.toString()
}
