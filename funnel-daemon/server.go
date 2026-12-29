package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"html"
	"io"
	"log"
	"mime"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

type slidingLimiter struct {
	mu     sync.Mutex
	max    int
	window time.Duration
	times  []time.Time
	clock  func() time.Time
}

func newSlidingLimiter(max int, window time.Duration, clock func() time.Time) *slidingLimiter {
	return &slidingLimiter{max: max, window: window, clock: clock}
}

func (l *slidingLimiter) allow() (bool, int) {
	l.mu.Lock()
	defer l.mu.Unlock()
	now := l.clock()
	cutoff := now.Add(-l.window)
	kept := l.times[:0]
	for _, t := range l.times {
		if t.After(cutoff) {
			kept = append(kept, t)
		}
	}
	l.times = kept
	if len(l.times) >= l.max {
		retry := int(l.times[0].Add(l.window).Sub(now).Seconds()) + 1
		if retry < 1 {
			retry = 1
		}
		return false, retry
	}
	l.times = append(l.times, now)
	return true, 0
}

const (
	maxSSEConns          = 8
	maxSSEConnsPerClient = 2
	logQueueSize         = 64
)

type logEntry struct {
	tool     string
	clientID string
	result   string
	barrier  chan struct{}
}

type daemonServer struct {
	fqdn         string
	baseURL      string
	store        *oauthStore
	bridge       appBridge
	regLimiter   *slidingLimiter
	sseMu        sync.Mutex
	sseTotal     int
	ssePerClient map[string]int
	shutdownCh   chan struct{}
	clock        func() time.Time
	logCh        chan logEntry
	logOnce      sync.Once
	logDropped   atomic.Int64
}

func newDaemonServer(fqdn string, store *oauthStore, bridge appBridge, clock func() time.Time) *daemonServer {
	if clock == nil {
		clock = time.Now
	}
	fqdn = strings.ToLower(strings.TrimSuffix(fqdn, "."))
	return &daemonServer{
		fqdn:         fqdn,
		baseURL:      "https://" + fqdn,
		store:        store,
		bridge:       bridge,
		regLimiter:   newSlidingLimiter(5, time.Minute, clock),
		ssePerClient: make(map[string]int),
		shutdownCh:   make(chan struct{}),
		clock:        clock,
		logCh:        make(chan logEntry, logQueueSize),
	}
}

func (s *daemonServer) startLogWorker() {
	s.logOnce.Do(func() {
		go func() {
			for {
				select {
				case entry := <-s.logCh:
					if entry.barrier != nil {
						close(entry.barrier)
						continue
					}
					if s.bridge != nil {
						ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
						s.bridge.LogOperation(ctx, entry.tool, entry.clientID, entry.result)
						cancel()
					}
				case <-s.shutdownCh:
					for {
						select {
						case entry := <-s.logCh:
							if entry.barrier != nil {
								close(entry.barrier)
							}
						default:
							return
						}
					}
				}
			}
		}()
	})
}

func (s *daemonServer) enqueueLog(tool, clientID, result string) {
	if s.bridge == nil {
		return
	}
	s.startLogWorker()
	select {
	case s.logCh <- logEntry{tool: tool, clientID: clientID, result: result}:
	default:
		s.logDropped.Add(1)
	}
}

func (s *daemonServer) flushLogs() {
	if s.bridge == nil {
		return
	}
	s.startLogWorker()
	done := make(chan struct{})
	select {
	case s.logCh <- logEntry{barrier: done}:
		select {
		case <-done:
		case <-s.shutdownCh:
		}
	case <-s.shutdownCh:
	}
}

func (s *daemonServer) acquireSSE(clientID string) bool {
	s.sseMu.Lock()
	defer s.sseMu.Unlock()
	if s.sseTotal >= maxSSEConns || s.ssePerClient[clientID] >= maxSSEConnsPerClient {
		return false
	}
	s.sseTotal++
	s.ssePerClient[clientID]++
	return true
}

func (s *daemonServer) releaseSSE(clientID string) {
	s.sseMu.Lock()
	defer s.sseMu.Unlock()
	if s.sseTotal > 0 {
		s.sseTotal--
	}
	if n := s.ssePerClient[clientID]; n <= 1 {
		delete(s.ssePerClient, clientID)
	} else {
		s.ssePerClient[clientID] = n - 1
	}
}

func (s *daemonServer) closeStreams() {
	select {
	case <-s.shutdownCh:
	default:
		close(s.shutdownCh)
	}
}

// normalizePath handles trailing slashes, resource-appended discovery paths,
// openid-configuration, and any prefix ending in /oauth/{register,authorize,token,revoke} or /mcp.
// Unknown paths remain untouched so they still return 404.
func normalizePath(raw string) string {
	p := strings.TrimRight(raw, "/")
	if p == "" {
		p = "/"
	}
	switch {
	case p == "/.well-known/oauth-protected-resource" ||
		strings.HasSuffix(p, "/.well-known/oauth-protected-resource") ||
		strings.HasSuffix(p, "/.well-known/oauth-protected-resource/mcp"):
		return "/.well-known/oauth-protected-resource"
	case p == "/.well-known/oauth-authorization-server" ||
		strings.HasSuffix(p, "/.well-known/oauth-authorization-server") ||
		strings.HasSuffix(p, "/.well-known/oauth-authorization-server/mcp"):
		return "/.well-known/oauth-authorization-server"
	case p == "/.well-known/openid-configuration" ||
		strings.HasSuffix(p, "/.well-known/openid-configuration") ||
		strings.HasSuffix(p, "/.well-known/openid-configuration/mcp"):
		return "/.well-known/openid-configuration"
	case p == "/token" || strings.HasSuffix(p, "/oauth/token") || strings.HasSuffix(p, "/mcp/token"):
		return "/oauth/token"
	case p == "/register" || strings.HasSuffix(p, "/oauth/register") || strings.HasSuffix(p, "/mcp/register"):
		return "/oauth/register"
	case p == "/authorize" || strings.HasSuffix(p, "/oauth/authorize") || strings.HasSuffix(p, "/mcp/authorize"):
		return "/oauth/authorize"
	case p == "/revoke" || strings.HasSuffix(p, "/oauth/revoke") || strings.HasSuffix(p, "/mcp/revoke"):
		return "/oauth/revoke"
	case p == "/mcp" || strings.HasSuffix(p, "/mcp"):
		return "/mcp"
	}
	return p
}

func sanitizeRawPath(raw string) string {
	clean := cleanClientName(raw)
	if len(clean) > 128 {
		clean = clean[:128]
	}
	if clean == "" {
		return "/"
	}
	return clean
}

func (s *daemonServer) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	rawPath := sanitizeRawPath(r.URL.Path)
	path := normalizePath(r.URL.Path)

	switch path {
	case "/.well-known/oauth-protected-resource":
		s.enqueueLog("http_req", r.Method, rawPath)
		if r.Method != http.MethodGet {
			methodNotAllowed(w, "GET")
			return
		}
		s.handleProtectedResource(w, r)
	case "/.well-known/oauth-authorization-server", "/.well-known/openid-configuration":
		s.enqueueLog("http_req", r.Method, rawPath)
		if r.Method != http.MethodGet {
			methodNotAllowed(w, "GET")
			return
		}
		s.handleAuthServerDiscovery(w, r)
	case "/oauth/register":
		s.enqueueLog("http_req", r.Method, rawPath)
		if r.Method != http.MethodPost {
			methodNotAllowed(w, "POST")
			return
		}
		if !s.requirePairingOpen(w, r.Context()) {
			return
		}
		s.handleRegister(w, r)
	case "/oauth/authorize":
		s.enqueueLog("http_req", r.Method, rawPath)
		if r.Method != http.MethodGet && r.Method != http.MethodPost {
			methodNotAllowed(w, "GET, POST")
			return
		}
		if r.Method == http.MethodPost && !s.checkAuthorizePostCSRF(w, r) {
			return
		}
		if !s.requirePairingOpen(w, r.Context()) {
			return
		}
		if r.Method == http.MethodGet {
			s.handleAuthorizeGet(w, r)
		} else {
			s.handleAuthorizePost(w, r)
		}
	case "/oauth/token":
		s.enqueueLog("http_req", r.Method, rawPath)
		if r.Method != http.MethodPost {
			methodNotAllowed(w, "POST")
			return
		}
		s.handleToken(w, r)
	case "/oauth/revoke":
		s.enqueueLog("http_req", r.Method, rawPath)
		if r.Method != http.MethodPost {
			methodNotAllowed(w, "POST")
			return
		}
		s.handleRevoke(w, r)
	case "/mcp":
		if r.Method != http.MethodPost && r.Method != http.MethodGet && r.Method != http.MethodDelete {
			methodNotAllowed(w, "GET, POST, DELETE")
			return
		}
		s.handleMCP(w, r)
	default:
		// Never forward unauthenticated unknown-path Funnel spam to the app channel.
		writeJSON(w, http.StatusNotFound, map[string]string{
			"error":             "not_found",
			"error_description": "unknown path",
		})
	}
}

func (s *daemonServer) isAllowedAuthorizeOrigin(origin string) bool {
	if origin == "" || strings.EqualFold(origin, "null") {
		return true
	}
	if strings.EqualFold(origin, s.baseURL) {
		return true
	}
	switch strings.ToLower(origin) {
	case "http://127.0.0.1:8765", "http://localhost:8765", "http://[::1]:8765":
		return true
	}
	return false
}

func (s *daemonServer) checkAuthorizePostCSRF(w http.ResponseWriter, r *http.Request) bool {
	if origin := strings.TrimSpace(r.Header.Get("Origin")); origin != "" {
		if !s.isAllowedAuthorizeOrigin(origin) {
			writeJSON(w, http.StatusForbidden, map[string]string{
				"error":             "access_denied",
				"error_description": "origin not allowed",
			})
			return false
		}
	}
	if strings.EqualFold(strings.TrimSpace(r.Header.Get("Sec-Fetch-Site")), "cross-site") {
		writeJSON(w, http.StatusForbidden, map[string]string{
			"error":             "access_denied",
			"error_description": "cross-site request refused",
		})
		return false
	}
	return true
}

func (s *daemonServer) requirePairingOpen(w http.ResponseWriter, ctx context.Context) bool {
	st, err := s.bridge.GetState(ctx)
	if err != nil || !st.PairingWindowOpen {
		writeJSON(w, http.StatusForbidden, map[string]string{
			"error":             "pairing_closed",
			"error_description": "pairing window is closed; open it in the NabdPhone app",
		})
		return false
	}
	return true
}

func (s *daemonServer) handleProtectedResource(w http.ResponseWriter, r *http.Request) {
	rawPath := sanitizeRawPath(r.URL.Path)
	resource := s.baseURL + "/mcp"
	log.Printf("daemon_discovery method=%s path=%s status=200 resource=%s auth_server=%s", r.Method, rawPath, resource, s.baseURL)
	if s.bridge != nil {
		s.bridge.LogOperation(r.Context(), "discovery", r.Method, rawPath+"->200:"+resource)
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusOK, map[string]any{
		"resource":                 resource,
		"authorization_servers":    []string{s.baseURL},
		"scopes_supported":         []string{scopeRead, scopeControl},
		"bearer_methods_supported": []string{"header"},
	})
}

func (s *daemonServer) handleAuthServerDiscovery(w http.ResponseWriter, r *http.Request) {
	rawPath := sanitizeRawPath(r.URL.Path)
	tokenEndpoint := s.baseURL + "/oauth/token"
	log.Printf("daemon_discovery method=%s path=%s status=200 token_endpoint=%s", r.Method, rawPath, tokenEndpoint)
	if s.bridge != nil {
		s.bridge.LogOperation(r.Context(), "discovery", r.Method, rawPath+"->200:"+tokenEndpoint)
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusOK, map[string]any{
		"issuer":                                s.baseURL,
		"authorization_endpoint":                s.baseURL + "/oauth/authorize",
		"token_endpoint":                        tokenEndpoint,
		"registration_endpoint":                 s.baseURL + "/oauth/register",
		"revocation_endpoint":                   s.baseURL + "/oauth/revoke",
		"response_types_supported":              []string{"code"},
		"grant_types_supported":                 []string{"authorization_code", "refresh_token"},
		"scopes_supported":                      []string{scopeRead, scopeControl},
		"code_challenge_methods_supported":      []string{"S256"},
		"token_endpoint_auth_methods_supported": supportedAuthMethods,
		"revocation_endpoint_auth_methods_supported": supportedAuthMethods,
	})
}

func (s *daemonServer) handleRegister(w http.ResponseWriter, r *http.Request) {
	if ok, retry := s.regLimiter.allow(); !ok {
		w.Header().Set("Retry-After", strconv.Itoa(retry))
		writeJSON(w, http.StatusTooManyRequests, map[string]string{
			"error":             "temporarily_unavailable",
			"error_description": "too many registrations",
		})
		return
	}
	body, err := io.ReadAll(io.LimitReader(r.Body, 64<<10))
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid_client_metadata", "error_description": "unreadable body"})
		return
	}
	var req struct {
		ClientName              string   `json:"client_name"`
		RedirectURIs            []string `json:"redirect_uris"`
		Scope                   string   `json:"scope"`
		TokenEndpointAuthMethod string   `json:"token_endpoint_auth_method"`
	}
	if err := json.Unmarshal(body, &req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid_client_metadata", "error_description": "request body must be a JSON object"})
		return
	}
	res := s.store.RegisterClient(req.ClientName, req.RedirectURIs, req.Scope, req.TokenEndpointAuthMethod)
	if res.ErrCode != "" {
		s.bridge.LogOperation(r.Context(), "oauth_register", cleanClientName(req.ClientName), "error:"+res.ErrCode)
		writeJSON(w, http.StatusBadRequest, map[string]string{
			"error":             res.ErrCode,
			"error_description": res.ErrDesc,
		})
		return
	}
	s.bridge.LogOperation(r.Context(), "oauth_register", res.Client.Name, "ok:"+res.TokenEndpointAuthMethod)
	w.Header().Set("Cache-Control", "no-store")
	resp := map[string]any{
		"client_id":                  res.Client.ClientID,
		"client_id_issued_at":        res.Client.CreatedAtMs / 1000,
		"client_name":                res.Client.Name,
		"redirect_uris":              res.Client.RedirectURIs,
		"grant_types":                []string{"authorization_code", "refresh_token"},
		"response_types":             []string{"code"},
		"scope":                      res.Client.Scope,
		"token_endpoint_auth_method": res.TokenEndpointAuthMethod,
	}
	if res.ClientSecret != "" {
		resp["client_secret"] = res.ClientSecret
		resp["client_secret_expires_at"] = 0
	}
	writeJSON(w, http.StatusCreated, resp)
}

type authorizeParams struct {
	client      clientRecord
	redirectURI string
	scope       string
	state       string
	challenge   string
}

func (s *daemonServer) validateAuthorize(vals url.Values) (*authorizeParams, int, string, string, bool) {
	clientID := vals.Get("client_id")
	redirectURI := vals.Get("redirect_uri")
	state := vals.Get("state")
	if strings.TrimSpace(clientID) == "" || strings.TrimSpace(redirectURI) == "" {
		return nil, http.StatusBadRequest, "invalid_request", "client_id and redirect_uri are required", false
	}
	client, ok := s.store.GetClient(clientID)
	if !ok {
		return nil, http.StatusBadRequest, "invalid_client", "unknown client", false
	}
	uriAllowed := false
	for _, u := range client.RedirectURIs {
		if u == redirectURI {
			uriAllowed = true
			break
		}
	}
	if !uriAllowed {
		return nil, http.StatusBadRequest, "invalid_request", "redirect_uri is not registered for this client", false
	}
	if vals.Get("response_type") != "code" {
		return &authorizeParams{client: client, redirectURI: redirectURI, state: state}, 0, "unsupported_response_type", "only response_type=code is supported", true
	}
	effScopes := withReadScope(parseScopes(vals.Get("scope")))
	if errCode := validateScopes(effScopes); errCode != "" {
		return &authorizeParams{client: client, redirectURI: redirectURI, state: state}, 0, errCode, "unsupported scope", true
	}
	regScopes := parseScopes(client.Scope)
	for _, sc := range effScopes {
		if !hasScope(regScopes, sc) {
			return &authorizeParams{client: client, redirectURI: redirectURI, state: state}, 0, "invalid_scope", "scope exceeds the scope the client registered", true
		}
	}
	if vals.Get("code_challenge_method") != "S256" {
		return &authorizeParams{client: client, redirectURI: redirectURI, state: state}, 0, "invalid_request", "code_challenge_method must be S256", true
	}
	challenge := vals.Get("code_challenge")
	if !isValidCodeChallenge(challenge) {
		return &authorizeParams{client: client, redirectURI: redirectURI, state: state}, 0, "invalid_request", "code_challenge must be S256 (43-128 base64url chars)", true
	}
	return &authorizeParams{
		client:      client,
		redirectURI: redirectURI,
		scope:       strings.Join(effScopes, " "),
		state:       state,
		challenge:   challenge,
	}, 0, "", "", false
}

func authorizeFormAction(rawPath string) string {
	p := strings.TrimRight(rawPath, "/")
	if p == "/authorize" {
		return "/authorize"
	}
	return "/oauth/authorize"
}

func (s *daemonServer) handleAuthorizeGet(w http.ResponseWriter, r *http.Request) {
	ap, status, _, desc, shouldRedirect := s.validateAuthorize(r.URL.Query())
	if status != 0 {
		writeHTML(w, status, errorHTML("خطأ في الاقتران", desc), "")
		return
	}
	if shouldRedirect {
		redirectError(w, ap.redirectURI, desc, "invalid_request", ap.state)
		return
	}
	writeHTML(w, http.StatusOK, consentHTML(ap, "", authorizeFormAction(r.URL.Path)), cspOrigin(ap.redirectURI))
}

func (s *daemonServer) handleAuthorizePost(w http.ResponseWriter, r *http.Request) {
	if err := r.ParseForm(); err != nil {
		writeHTML(w, http.StatusBadRequest, errorHTML("خطأ في الاقتران", "malformed form"), "")
		return
	}
	ap, status, errCode, desc, shouldRedirect := s.validateAuthorize(r.PostForm)
	if status != 0 {
		writeHTML(w, status, errorHTML("خطأ في الاقتران", desc), "")
		return
	}
	if shouldRedirect {
		redirectError(w, ap.redirectURI, desc, errCode, ap.state)
		return
	}
	if r.PostForm.Get("action") == "deny" {
		s.bridge.LogOperation(r.Context(), "oauth_authorize", ap.client.Name, "error:access_denied")
		redirectError(w, ap.redirectURI, "user denied the request", "access_denied", ap.state)
		return
	}

	wantsControl := hasScope(parseScopes(ap.scope), scopeControl) && r.PostForm.Get("grant_control") == "1"
	var granted []string
	for _, sc := range parseScopes(ap.scope) {
		if sc != scopeControl || wantsControl {
			granted = append(granted, sc)
		}
	}
	grantedScope := strings.Join(granted, " ")

	approval, err := s.bridge.ApprovePairing(r.Context(), r.PostForm.Get("pairing_code"), ap.client.ClientID)
	actionPath := authorizeFormAction(r.URL.Path)
	if err != nil {
		writeHTML(w, http.StatusServiceUnavailable, consentHTML(ap, "تعذّر التحقق من رمز الاقتران مع التطبيق. حاول مرة أخرى.", actionPath), cspOrigin(ap.redirectURI))
		return
	}
	if !approval.OK {
		s.bridge.LogOperation(r.Context(), "oauth_authorize", ap.client.Name, "error:pairing_"+approval.Status)
		switch approval.Status {
		case "locked":
			retry := (approval.RetryAfterMs + 999) / 1000
			if retry < 1 {
				retry = 1
			}
			w.Header().Set("Retry-After", strconv.FormatInt(retry, 10))
			writeHTML(w, http.StatusTooManyRequests, errorHTML("تم إيقاف محاولات الاقتران مؤقتًا", "عدد كبير من المحاولات الفاشلة. حاول بعد قليل."), "")
		case "unavailable":
			writeHTML(w, http.StatusForbidden, consentHTML(ap, "لا يوجد رمز اقتران صالح. اضغط «رمز جديد» في التطبيق ثم أعد المحاولة.", actionPath), cspOrigin(ap.redirectURI))
		case "expired":
			writeHTML(w, http.StatusForbidden, consentHTML(ap, "انتهت صلاحية رمز الاقتران أو استُهلك. ولّد رمزاً جديداً من التطبيق ثم أعد المحاولة.", actionPath), cspOrigin(ap.redirectURI))
		case "conflict":
			writeHTML(w, http.StatusForbidden, consentHTML(ap, "هذا الرمز محجوز لعميل آخر بدأ الاقتران.", actionPath), cspOrigin(ap.redirectURI))
		case "storage_failed":
			writeHTML(w, http.StatusServiceUnavailable, consentHTML(ap, "تعذّر حفظ حالة الاقتران على الهاتف.", actionPath), cspOrigin(ap.redirectURI))
		default:
			writeHTML(w, http.StatusForbidden, consentHTML(ap, "رمز الاقتران غير صحيح. أعد إدخال الرمز من الهاتف.", actionPath), cspOrigin(ap.redirectURI))
		}
		return
	}

	code, cErr, cDesc := s.store.CreateAuthorizationCode(ap.client.ClientID, ap.redirectURI, grantedScope, ap.challenge, approval.SessionID)
	if cErr != "" {
		s.bridge.LogOperation(r.Context(), "oauth_authorize", ap.client.Name, "error:"+cErr)
		redirectError(w, ap.redirectURI, cDesc, cErr, ap.state)
		return
	}
	s.bridge.LogOperation(r.Context(), "oauth_authorize", ap.client.Name, "ok")
	redirectWithCode(w, ap.redirectURI, code, ap.state)
}

func parseTokenParams(w http.ResponseWriter, r *http.Request) (url.Values, error) {
	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 64<<10))
	if err != nil {
		return nil, err
	}
	mediaType := ""
	if ct := strings.TrimSpace(r.Header.Get("Content-Type")); ct != "" {
		mt, _, err := mime.ParseMediaType(ct)
		if err != nil {
			return nil, err
		}
		mediaType = strings.ToLower(mt)
	}
	switch mediaType {
	case "application/json":
		var raw map[string]any
		if err := json.Unmarshal(body, &raw); err != nil {
			return nil, err
		}
		vals := url.Values{}
		for k, v := range raw {
			str, ok := v.(string)
			if !ok {
				return nil, errors.New("non-string token field")
			}
			vals.Set(k, str)
		}
		return vals, nil
	case "", "application/x-www-form-urlencoded":
		return url.ParseQuery(string(body))
	default:
		return nil, errors.New("unsupported content type")
	}
}

func (s *daemonServer) handleToken(w http.ResponseWriter, r *http.Request) {
	form, err := parseTokenParams(w, r)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid_request", "error_description": "malformed token request"})
		return
	}
	clientID, clientSecret, authMethod := extractClientAuthFromValues(r, form)
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Pragma", "no-cache")

	switch form.Get("grant_type") {
	case "authorization_code":
		code := form.Get("code")
		sessionID := s.store.CodePairingSession(code)
		_, redirectSent := form["redirect_uri"]
		res := s.store.ExchangeAuthorizationCode(
			code,
			clientID,
			form.Get("redirect_uri"),
			redirectSent,
			form.Get("code_verifier"),
			clientSecret,
			authMethod,
		)
		if res.ErrCode == "" && sessionID != "" {
			// Complete the pairing session in the app (burn code, close window).
			comp, err := s.bridge.CompletePairing(r.Context(), res.ClientID, sessionID)
			if err == nil && !comp.OK && comp.Reason == "stale_session" {
				s.store.RevokeToken(res.AccessToken, res.ClientID, clientSecret, authMethod)
				s.bridge.LogOperation(r.Context(), "oauth_token", res.ClientID, "error:invalid_grant")
				writeJSON(w, http.StatusBadRequest, map[string]string{
					"error":             "invalid_grant",
					"error_description": "pairing session was cancelled",
				})
				return
			}
			s.store.InvalidatePendingCodes()
		}
		if res.ErrCode != "" {
			s.bridge.LogOperation(r.Context(), "oauth_token", clientID, "error:"+res.ErrCode)
			writeTokenError(w, res)
			return
		}
		s.bridge.LogOperation(r.Context(), "oauth_token", res.ClientID, "ok:authorization_code")
		writeJSON(w, http.StatusOK, map[string]any{
			"access_token":  res.AccessToken,
			"token_type":    "Bearer",
			"expires_in":    res.ExpiresIn,
			"refresh_token": res.RefreshToken,
			"scope":         res.Scope,
		})
	case "refresh_token":
		res := s.store.RotateRefreshToken(form.Get("refresh_token"), clientID, clientSecret, authMethod)
		if res.ErrCode != "" {
			s.bridge.LogOperation(r.Context(), "oauth_token", clientID, "error:"+res.ErrCode)
			writeTokenError(w, res)
			return
		}
		s.bridge.LogOperation(r.Context(), "oauth_token", res.ClientID, "ok:refresh_token")
		writeJSON(w, http.StatusOK, map[string]any{
			"access_token":  res.AccessToken,
			"token_type":    "Bearer",
			"expires_in":    res.ExpiresIn,
			"refresh_token": res.RefreshToken,
			"scope":         res.Scope,
		})
	case "":
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid_request", "error_description": "grant_type is required"})
	default:
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "unsupported_grant_type", "error_description": "unsupported grant_type"})
	}
}

func (s *daemonServer) handleRevoke(w http.ResponseWriter, r *http.Request) {
	if err := r.ParseForm(); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": "invalid_request", "error_description": "malformed form"})
		return
	}
	clientID, clientSecret, authMethod := extractClientAuth(r)
	s.store.RevokeToken(r.PostForm.Get("token"), clientID, clientSecret, authMethod)
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Pragma", "no-cache")
	w.WriteHeader(http.StatusOK)
}

// handleMCP serves GET (SSE stream), POST (JSON-RPC 2.0), and DELETE (session close) on /mcp.
// Origin is intentionally not restricted on /mcp (an explicit Phase 1 exception to the MCP spec's
// DNS-rebinding Origin check) so web-based MCP clients can connect directly; access is gated by
// Bearer token validation instead.
func (s *daemonServer) handleMCP(w http.ResponseWriter, r *http.Request) {
	token := extractBearer(r)
	clientID, scopeStr, valid, reason := "", "", false, "missing_token"
	if token != "" {
		clientID, scopeStr, valid, reason = s.store.ValidateAccessToken(token)
	}
	if !valid {
		var rpcID any
		if r.Method == http.MethodPost {
			if bodyBytes, err := io.ReadAll(io.LimitReader(r.Body, 4<<20)); err == nil {
				rpcID = extractRPCID(bodyBytes)
			}
		}
		meta := `resource_metadata="` + s.baseURL + `/.well-known/oauth-protected-resource"`
		www := `Bearer realm="nabdphone", ` + meta
		if token != "" {
			www += `, error="invalid_token", error_description="` + reason + `"`
		}
		w.Header().Set("WWW-Authenticate", www)
		writeJSON(w, http.StatusUnauthorized, jsonRPCError(rpcID, jsonRPCUnauthorized, "unauthorized: "+reason))
		return
	}
	if r.Method == http.MethodDelete {
		w.WriteHeader(http.StatusOK)
		return
	}
	if r.Method == http.MethodGet {
		if !s.acquireSSE(clientID) {
			writeJSON(w, http.StatusServiceUnavailable, map[string]string{
				"error":             "temporarily_unavailable",
				"error_description": "too many open SSE streams",
			})
			return
		}
		defer s.releaseSSE(clientID)
		w.Header().Set("Content-Type", "text/event-stream; charset=utf-8")
		w.Header().Set("Cache-Control", "no-cache")
		w.WriteHeader(http.StatusOK)
		rc := http.NewResponseController(w)
		send := func(msg string) bool {
			_ = rc.SetWriteDeadline(time.Now().Add(10 * time.Second))
			defer func() { _ = rc.SetWriteDeadline(time.Time{}) }()
			if _, err := io.WriteString(w, msg); err != nil {
				return false
			}
			return rc.Flush() == nil
		}
		if !send(": ok\n\n") {
			return
		}
		ticker := time.NewTicker(25 * time.Second)
		defer ticker.Stop()
		for {
			select {
			case <-r.Context().Done():
				return
			case <-s.shutdownCh:
				return
			case <-ticker.C:
				if _, _, ok, _ := s.store.ValidateAccessToken(token); !ok {
					return
				}
				if !send(": keepalive\n\n") {
					return
				}
			}
		}
	}
	bodyBytes, err := io.ReadAll(io.LimitReader(r.Body, 4<<20))
	if err != nil {
		writeJSON(w, http.StatusBadRequest, jsonRPCError(nil, jsonRPCParseError, "Parse error"))
		return
	}
	scopes := parseScopes(scopeStr)
	trimmed := bytesTrimSpace(bodyBytes)
	if len(trimmed) == 0 {
		writeJSON(w, http.StatusBadRequest, jsonRPCError(nil, jsonRPCParseError, "Parse error"))
		return
	}
	if trimmed[0] == '[' {
		var items []json.RawMessage
		if err := json.Unmarshal(trimmed, &items); err != nil || len(items) == 0 {
			writeJSON(w, http.StatusBadRequest, jsonRPCError(nil, jsonRPCInvalidRequest, "Invalid Request"))
			return
		}
		if len(items) > mcpMaxBatch {
			writeJSON(w, http.StatusBadRequest, jsonRPCError(nil, jsonRPCInvalidRequest, "batch too large"))
			return
		}
		var responses []map[string]any
		for _, item := range items {
			if _, _, ok, _ := s.store.ValidateAccessToken(token); !ok {
				responses = append(responses, jsonRPCError(extractRPCID(item), jsonRPCUnauthorized, "unauthorized"))
				continue
			}
			_, resp := handleMCPObject(r.Context(), item, clientID, scopes, s.bridge)
			if resp != nil {
				responses = append(responses, resp)
			}
		}
		if len(responses) == 0 {
			w.WriteHeader(http.StatusAccepted)
			return
		}
		writeJSON(w, http.StatusOK, responses)
		return
	}
	status, resp := handleMCPObject(r.Context(), trimmed, clientID, scopes, s.bridge)
	if resp == nil {
		w.WriteHeader(http.StatusAccepted)
		return
	}
	writeJSON(w, status, resp)
}

func extractClientAuth(r *http.Request) (string, string, string) {
	return extractClientAuthFromValues(r, r.PostForm)
}

func extractClientAuthFromValues(r *http.Request, form url.Values) (string, string, string) {
	auth := r.Header.Get("Authorization")
	if len(auth) > 6 && strings.EqualFold(auth[:6], "Basic ") {
		raw, err := base64.StdEncoding.DecodeString(strings.TrimSpace(auth[6:]))
		if err == nil {
			parts := strings.SplitN(string(raw), ":", 2)
			if len(parts) == 2 {
				id, _ := url.QueryUnescape(parts[0])
				sec, _ := url.QueryUnescape(parts[1])
				return id, sec, "client_secret_basic"
			}
		}
		return "", "", "client_secret_basic"
	}
	sec := form.Get("client_secret")
	method := "none"
	if sec != "" {
		method = "client_secret_post"
	}
	return form.Get("client_id"), sec, method
}

func extractBearer(r *http.Request) string {
	auth := strings.TrimSpace(r.Header.Get("Authorization"))
	parts := strings.Fields(auth)
	if len(parts) != 2 || !strings.EqualFold(parts[0], "Bearer") {
		return ""
	}
	return parts[1]
}

func extractRPCID(raw []byte) any {
	var obj struct {
		ID any `json:"id"`
	}
	if err := json.Unmarshal(raw, &obj); err != nil {
		return nil
	}
	return obj.ID
}

func writeTokenError(w http.ResponseWriter, res tokenResult) {
	status := http.StatusBadRequest
	if res.ErrCode == "invalid_client" {
		status = http.StatusUnauthorized
		w.Header().Set("WWW-Authenticate", `Basic realm="nabdphone"`)
	}
	writeJSON(w, status, map[string]string{
		"error":             res.ErrCode,
		"error_description": res.ErrDesc,
	})
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func writeHTML(w http.ResponseWriter, status int, body, formActionOrigin string) {
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("X-Frame-Options", "DENY")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Referrer-Policy", "no-referrer")
	csp := "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'"
	if formActionOrigin != "" {
		csp += " " + formActionOrigin
	}
	csp += "; frame-ancestors 'none'"
	w.Header().Set("Content-Security-Policy", csp)
	w.WriteHeader(status)
	_, _ = io.WriteString(w, body)
}

func methodNotAllowed(w http.ResponseWriter, allow string) {
	w.Header().Set("Allow", allow)
	writeJSON(w, http.StatusMethodNotAllowed, map[string]string{
		"error":             "invalid_request",
		"error_description": "method not allowed",
	})
}

func cspOrigin(redirectURI string) string {
	u, err := url.Parse(redirectURI)
	if err != nil {
		return ""
	}
	scheme := strings.ToLower(u.Scheme)
	if scheme != "http" && scheme != "https" {
		return ""
	}
	if u.Host == "" {
		return ""
	}
	return scheme + "://" + u.Host
}

func redirectWithCode(w http.ResponseWriter, base, code, state string) {
	q := url.Values{}
	q.Set("code", code)
	if state != "" {
		q.Set("state", state)
	}
	sep := "?"
	if strings.Contains(base, "?") {
		sep = "&"
	}
	w.Header().Set("Location", base+sep+q.Encode())
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(http.StatusFound)
}

func redirectError(w http.ResponseWriter, base, desc, errCode, state string) {
	q := url.Values{}
	q.Set("error", errCode)
	if desc != "" {
		q.Set("error_description", desc)
	}
	if state != "" {
		q.Set("state", state)
	}
	sep := "?"
	if strings.Contains(base, "?") {
		sep = "&"
	}
	w.Header().Set("Location", base+sep+q.Encode())
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(http.StatusFound)
}

func errorHTML(title, desc string) string {
	return `<!DOCTYPE html><html lang="ar" dir="rtl"><head><meta charset="utf-8"><title>` +
		html.EscapeString(title) + `</title></head><body style="font-family:sans-serif;margin:24px;color:#17251d;background:#f3ede0;"><h1>` +
		html.EscapeString(title) + `</h1><p>` + html.EscapeString(desc) + `</p></body></html>`
}

func consentHTML(ap *authorizeParams, errMsg, actionPath string) string {
	if actionPath == "" {
		actionPath = "/oauth/authorize"
	}
	var b strings.Builder
	b.WriteString(`<!DOCTYPE html><html lang="ar" dir="rtl"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><title>NabdPhone — موافقة الاقتران</title></head>`)
	b.WriteString(`<body style="font-family:sans-serif;margin:24px;color:#17251d;background:#f3ede0;"><h1>ربط عميل MCP بهذا الهاتف</h1>`)
	asksControl := hasScope(parseScopes(ap.scope), scopeControl)
	if asksControl {
		b.WriteString(`<p>يطلب العميل التالي القراءة من هذا الهاتف والتحكم به:</p>`)
	} else {
		b.WriteString(`<p>يطلب العميل التالي الوصول للقراءة فقط من هذا الهاتف:</p>`)
	}
	b.WriteString(`<p><strong>` + html.EscapeString(ap.client.Name) + `</strong> (` + html.EscapeString(ap.client.ClientID) + `)</p>`)
	b.WriteString(`<p style="color:#9b2226;font-weight:bold;">عميل غير موثّق — الاسم مُعلن من العميل نفسه</p>`)
	b.WriteString(`<p>النطاق المطلوب: <code>` + html.EscapeString(ap.scope) + `</code></p>`)
	b.WriteString(`<p>إعادة التوجيه إلى: <code>` + html.EscapeString(ap.redirectURI) + `</code></p>`)
	if errMsg != "" {
		b.WriteString(`<p style="color:#9b2226;font-weight:bold;">` + html.EscapeString(errMsg) + `</p>`)
	}
	b.WriteString(`<form method="post" action="` + html.EscapeString(actionPath) + `">`)
	if asksControl {
		b.WriteString(`<div style="border:2px solid #9b2226;border-radius:8px;padding:12px;margin:12px 0;">`)
		b.WriteString(`<p><strong>هذا العميل يطلب أيضاً صلاحية التحكم بالهاتف (phone:control)</strong></p>`)
		b.WriteString(`<p><label><input type="checkbox" name="grant_control" value="1"> أمنح هذا العميل صلاحية التحكم (اختياري)</label></p></div>`)
	}
	writeHidden(&b, "client_id", ap.client.ClientID)
	writeHidden(&b, "redirect_uri", ap.redirectURI)
	writeHidden(&b, "response_type", "code")
	writeHidden(&b, "scope", ap.scope)
	writeHidden(&b, "code_challenge", ap.challenge)
	writeHidden(&b, "code_challenge_method", "S256")
	if ap.state != "" {
		writeHidden(&b, "state", ap.state)
	}
	b.WriteString(`<p><label for="pairing_code">رمز الاقتران (من شاشة الهاتف، ٦ أرقام)</label></p>`)
	b.WriteString(`<p><input id="pairing_code" name="pairing_code" type="text" inputmode="numeric" autocomplete="off" required style="font-size:24px;letter-spacing:4px;direction:ltr;text-align:center;padding:10px;" dir="ltr"></p>`)
	b.WriteString(`<p><button type="submit" name="action" value="approve" style="font-size:18px;padding:12px 20px;">موافقة وربط</button> `)
	b.WriteString(`<button type="submit" name="action" value="deny" formnovalidate style="font-size:18px;padding:12px 20px;">رفض</button></p></form></body></html>`)
	return b.String()
}

func writeHidden(b *strings.Builder, name, val string) {
	b.WriteString(`<input type="hidden" name="` + html.EscapeString(name) + `" value="` + html.EscapeString(val) + `">`)
}
