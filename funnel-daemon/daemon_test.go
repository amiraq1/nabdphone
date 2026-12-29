package main

import (
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"
)

type fakeBridge struct {
	mu          sync.Mutex
	state       appState
	pairingCode string
	claimedBy   string
	sessionID   string
	completed   bool
	toolHandler func(name string, args json.RawMessage, clientID string, scopes []string) toolCallResult
	logs        []string
}

func (f *fakeBridge) GetState(context.Context) (appState, error) {
	return f.state, nil
}

func (f *fakeBridge) ApprovePairing(_ context.Context, code, clientID string) (pairingApprovalResult, error) {
	if !f.state.PairingWindowOpen {
		return pairingApprovalResult{OK: false, Status: "expired"}, nil
	}
	if code != f.pairingCode {
		return pairingApprovalResult{OK: false, Status: "invalid"}, nil
	}
	if f.claimedBy != "" && f.claimedBy != clientID {
		return pairingApprovalResult{OK: false, Status: "conflict"}, nil
	}
	f.claimedBy = clientID
	if f.sessionID == "" {
		f.sessionID = "sess-1"
	}
	return pairingApprovalResult{OK: true, SessionID: f.sessionID}, nil
}

func (f *fakeBridge) CompletePairing(_ context.Context, clientID, sessionID string) (pairingCompleteResult, error) {
	if f.sessionID != sessionID || f.claimedBy != clientID {
		return pairingCompleteResult{OK: false, Reason: "stale_session"}, nil
	}
	f.completed = true
	f.state.PairingWindowOpen = false
	return pairingCompleteResult{OK: true}, nil
}

func (f *fakeBridge) CallTool(_ context.Context, name string, args json.RawMessage, clientID string, scopes []string) (toolCallResult, error) {
	if f.toolHandler != nil {
		return f.toolHandler(name, args, clientID, scopes), nil
	}
	return toolCallResult{HTTPStatus: 200, IsError: false, Text: `{"ok":true}`, LogResult: "ok"}, nil
}

func (f *fakeBridge) LogOperation(_ context.Context, tool, clientID, result string) {
	f.mu.Lock()
	f.logs = append(f.logs, tool+":"+clientID+":"+result)
	f.mu.Unlock()
}

func (f *fakeBridge) snapshotLogs() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	out := make([]string, len(f.logs))
	copy(out, f.logs)
	return out
}

func s256Challenge(verifier string) string {
	sum := sha256.Sum256([]byte(verifier))
	return base64.RawURLEncoding.EncodeToString(sum[:])
}

func TestDiscoveryAllFormats(t *testing.T) {
	store := newOAuthStore("", nil)
	srv := newDaemonServer("phone.tail1234.ts.net", store, &fakeBridge{}, nil)

	paths := []string{
		"/.well-known/oauth-protected-resource",
		"/.well-known/oauth-protected-resource/",
		"/.well-known/oauth-protected-resource/mcp",
		"/mcp/.well-known/oauth-protected-resource",
		"/.well-known/oauth-authorization-server",
		"/.well-known/oauth-authorization-server/mcp",
		"/mcp/.well-known/oauth-authorization-server",
		"/.well-known/openid-configuration",
		"/.well-known/openid-configuration/mcp",
		"/mcp/.well-known/openid-configuration",
	}
	for _, p := range paths {
		req := httptest.NewRequest(http.MethodGet, p, nil)
		rec := httptest.NewRecorder()
		srv.ServeHTTP(rec, req)
		if rec.Code != http.StatusOK {
			t.Fatalf("%s: got status %d, body %s", p, rec.Code, rec.Body.String())
		}
		var body map[string]any
		if err := json.Unmarshal(rec.Body.Bytes(), &body); err != nil {
			t.Fatalf("%s: invalid json: %v", p, err)
		}
		if strings.Contains(p, "protected-resource") {
			if body["resource"] != "https://phone.tail1234.ts.net/mcp" {
				t.Errorf("%s: resource = %v", p, body["resource"])
			}
		} else {
			if body["issuer"] != "https://phone.tail1234.ts.net" {
				t.Errorf("%s: issuer = %v", p, body["issuer"])
			}
			if body["token_endpoint"] != "https://phone.tail1234.ts.net/oauth/token" {
				t.Errorf("%s: token_endpoint = %v", p, body["token_endpoint"])
			}
		}
	}
}

func TestFullPairingFlowAndTokenPathVariants(t *testing.T) {
	now := time.Unix(1700000000, 0)
	clock := func() time.Time { return now }
	stateFile := filepath.Join(t.TempDir(), "oauth.json")
	store := newOAuthStore(stateFile, clock)
	bridge := &fakeBridge{
		state:       appState{PairingWindowOpen: true},
		pairingCode: "123456",
	}
	srv := newDaemonServer("phone.tail1234.ts.net", store, bridge, clock)

	// 1. Register public client (default auth method = none)
	regReq := httptest.NewRequest(http.MethodPost, "/oauth/register", strings.NewReader(`{
		"client_name": "Muse",
		"redirect_uris": ["https://muse.example/callback"],
		"scope": "phone:read phone:control"
	}`))
	regReq.Header.Set("Content-Type", "application/json")
	regReq.Header.Set("Origin", "https://muse.example")
	regRec := httptest.NewRecorder()
	srv.ServeHTTP(regRec, regReq)
	if regRec.Code != http.StatusCreated {
		t.Fatalf("register status %d: %s", regRec.Code, regRec.Body.String())
	}
	var regBody map[string]any
	_ = json.Unmarshal(regRec.Body.Bytes(), &regBody)
	clientID := regBody["client_id"].(string)
	if regBody["token_endpoint_auth_method"] != "none" {
		t.Fatalf("expected public client, got %v", regBody["token_endpoint_auth_method"])
	}

	verifier := "abcdefghijklmnopqrstuvwxyz0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"
	challenge := s256Challenge(verifier)

	// 2. GET /oauth/authorize from foreign Origin + Sec-Fetch-Site: cross-site => 200
	q := url.Values{
		"client_id":             {clientID},
		"redirect_uri":          {"https://muse.example/callback"},
		"response_type":         {"code"},
		"scope":                 {"phone:read phone:control"},
		"state":                 {"xyz"},
		"code_challenge":        {challenge},
		"code_challenge_method": {"S256"},
	}
	authGet := httptest.NewRequest(http.MethodGet, "/oauth/authorize?"+q.Encode(), nil)
	authGet.Header.Set("Origin", "https://muse.example")
	authGet.Header.Set("Sec-Fetch-Site", "cross-site")
	authGetRec := httptest.NewRecorder()
	srv.ServeHTTP(authGetRec, authGet)
	if authGetRec.Code != http.StatusOK {
		t.Fatalf("GET authorize status %d: %s", authGetRec.Code, authGetRec.Body.String())
	}

	// 3. POST /oauth/authorize from foreign Origin or cross-site => 403
	form := url.Values{
		"client_id":             {clientID},
		"redirect_uri":          {"https://muse.example/callback"},
		"response_type":         {"code"},
		"scope":                 {"phone:read phone:control"},
		"state":                 {"xyz"},
		"code_challenge":        {challenge},
		"code_challenge_method": {"S256"},
		"pairing_code":          {"123456"},
		"grant_control":         {"1"},
		"action":                {"approve"},
	}
	foreignPost := httptest.NewRequest(http.MethodPost, "/oauth/authorize", strings.NewReader(form.Encode()))
	foreignPost.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	foreignPost.Header.Set("Origin", "https://evil.example")
	foreignRec := httptest.NewRecorder()
	srv.ServeHTTP(foreignRec, foreignPost)
	if foreignRec.Code != http.StatusForbidden {
		t.Fatalf("foreign POST authorize expected 403, got %d", foreignRec.Code)
	}

	crossSitePost := httptest.NewRequest(http.MethodPost, "/oauth/authorize", strings.NewReader(form.Encode()))
	crossSitePost.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	crossSitePost.Header.Set("Sec-Fetch-Site", "cross-site")
	crossRec := httptest.NewRecorder()
	srv.ServeHTTP(crossRec, crossSitePost)
	if crossRec.Code != http.StatusForbidden {
		t.Fatalf("cross-site POST authorize expected 403, got %d", crossRec.Code)
	}

	// 4. Same-origin POST /oauth/authorize => 302 with code
	okPost := httptest.NewRequest(http.MethodPost, "/oauth/authorize", strings.NewReader(form.Encode()))
	okPost.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	okPost.Header.Set("Origin", "https://phone.tail1234.ts.net")
	okPost.Header.Set("Sec-Fetch-Site", "same-origin")
	okRec := httptest.NewRecorder()
	srv.ServeHTTP(okRec, okPost)
	if okRec.Code != http.StatusFound {
		t.Fatalf("same-origin POST authorize expected 302, got %d: %s", okRec.Code, okRec.Body.String())
	}
	loc, _ := url.Parse(okRec.Header().Get("Location"))
	code := loc.Query().Get("code")
	if code == "" || loc.Query().Get("state") != "xyz" {
		t.Fatalf("unexpected redirect location: %s", loc)
	}

	// 5. Token exchange via /mcp/oauth/token/ path variant (must not 404)
	tokForm := url.Values{
		"grant_type":    {"authorization_code"},
		"code":          {code},
		"client_id":     {clientID},
		"redirect_uri":  {"https://muse.example/callback"},
		"code_verifier": {verifier},
	}
	tokReq := httptest.NewRequest(http.MethodPost, "/mcp/oauth/token/", strings.NewReader(tokForm.Encode()))
	tokReq.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	tokRec := httptest.NewRecorder()
	srv.ServeHTTP(tokRec, tokReq)
	if tokRec.Code != http.StatusOK {
		t.Fatalf("token status %d: %s", tokRec.Code, tokRec.Body.String())
	}
	var tokBody map[string]any
	_ = json.Unmarshal(tokRec.Body.Bytes(), &tokBody)
	access := tokBody["access_token"].(string)
	refresh := tokBody["refresh_token"].(string)
	if int(tokBody["expires_in"].(float64)) != 600 {
		t.Errorf("expected 600s TTL, got %v", tokBody["expires_in"])
	}
	if !bridge.completed || bridge.state.PairingWindowOpen {
		t.Errorf("expected pairing window completed and closed")
	}

	// Verify /oauth/token and /oauth/token/ and /mcp/oauth/token don't 404
	for _, tp := range []string{"/oauth/token", "/oauth/token/", "/mcp/oauth/token", "/mcp/oauth/token/"} {
		r := httptest.NewRequest(http.MethodPost, tp, strings.NewReader("grant_type=refresh_token&client_id="+clientID+"&refresh_token=bogus"))
		r.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		rec := httptest.NewRecorder()
		srv.ServeHTTP(rec, r)
		if rec.Code == http.StatusNotFound {
			t.Errorf("%s returned 404", tp)
		}
	}

	// 6. MCP tool call via channel + sensitive/paused refusal
	mcpCall := func(tool string) (int, string) {
		payload := `{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"` + tool + `","arguments":{}}}`
		r := httptest.NewRequest(http.MethodPost, "/mcp", strings.NewReader(payload))
		r.Header.Set("Authorization", "Bearer "+access)
		rec := httptest.NewRecorder()
		srv.ServeHTTP(rec, r)
		return rec.Code, rec.Body.String()
	}

	status, body := mcpCall("phone_status")
	if status != http.StatusOK || !strings.Contains(body, `"isError":false`) {
		t.Fatalf("phone_status failed (%d): %s", status, body)
	}

	// Simulate sensitive app and paused refusal from Android channel
	bridge.toolHandler = func(name string, _ json.RawMessage, _ string, _ []string) toolCallResult {
		return toolCallResult{
			HTTPStatus: 200,
			IsError:    true,
			Text:       `{"refused":true,"code":"sensitive_app_blocked","reason":"sensitive_app_blocked"}`,
			LogResult:  "refused:sensitive_app_blocked",
		}
	}
	status, body = mcpCall("phone_get_tree")
	if status != http.StatusOK || !strings.Contains(body, "sensitive_app_blocked") {
		t.Fatalf("expected sensitive_app_blocked refusal (%d): %s", status, body)
	}

	bridge.toolHandler = func(name string, _ json.RawMessage, _ string, _ []string) toolCallResult {
		return toolCallResult{
			HTTPStatus: 200,
			IsError:    true,
			Text:       `{"refused":true,"code":"paused","reason":"paused"}`,
			LogResult:  "refused:paused",
		}
	}
	status, body = mcpCall("phone_get_tree")
	if status != http.StatusOK || !strings.Contains(body, "paused") {
		t.Fatalf("expected paused refusal (%d): %s", status, body)
	}

	// 7. Revoke token => subsequent MCP call returns 401
	revReq := httptest.NewRequest(http.MethodPost, "/oauth/revoke", strings.NewReader("token="+url.QueryEscape(refresh)+"&client_id="+clientID))
	revReq.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	revRec := httptest.NewRecorder()
	srv.ServeHTTP(revRec, revReq)
	if revRec.Code != http.StatusOK {
		t.Fatalf("revoke status %d", revRec.Code)
	}
	status, _ = mcpCall("phone_status")
	if status != http.StatusUnauthorized {
		t.Fatalf("expected 401 after revoke, got %d", status)
	}

	// 8. State persisted to file (hashes only, no plaintext secrets/tokens)
	reloaded := newOAuthStore(stateFile, clock)
	if _, ok := reloaded.GetClient(clientID); !ok {
		t.Errorf("expected persisted client in %s", stateFile)
	}
}

func TestChannelHMACSigningAndVerification(t *testing.T) {
	now := time.Unix(1700000000, 0)
	ts := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		reqTs := r.Header.Get(channelHeaderTs)
		reqSig := r.Header.Get(channelHeaderSig)
		expSig := signChannelRequest([]byte(testSecret), r.Method, r.URL.Path, reqTs, body)
		if !verifyChannelSignature(expSig, reqSig) {
			http.Error(w, "bad sig", http.StatusForbidden)
			return
		}
		respBody := []byte(`{"pairing_window_open":true,"paused":false,"revoked_epoch":1}`)
		respTs := strconv.FormatInt(now.UnixMilli(), 10)
		w.Header().Set(channelHeaderTs, respTs)
		w.Header().Set(channelHeaderSig, signChannelResponse([]byte(testSecret), 200, respTs, respBody))
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write(respBody)
	}))
	defer ts.Close()

	addr := strings.TrimPrefix(ts.URL, "http://")
	var gotEpoch int64
	client := newChannelClient(addr, testSecret, func(epoch int64) { gotEpoch = epoch })
	client.clock = func() time.Time { return now }

	st, err := client.GetState(context.Background())
	if err != nil {
		t.Fatalf("GetState failed: %v", err)
	}
	if !st.PairingWindowOpen || gotEpoch != 1 {
		t.Errorf("unexpected state=%+v epoch=%d", st, gotEpoch)
	}
}

func TestChannelSendsRevokedEpochAndSyncsPreExecutionRejection(t *testing.T) {
	now := time.Unix(1700000000, 0)
	dir := t.TempDir()
	stateFile := dir + "/daemon-oauth.json"
	store := newOAuthStore(stateFile, func() time.Time { return now })
	store.SyncRevokedEpoch(2)

	var seenHeaderEpoch string
	var seenBodyEpoch int64
	ts := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		seenHeaderEpoch = r.Header.Get(channelHeaderRevokedEpoch)
		var payload struct {
			RevokedEpoch int64 `json:"revoked_epoch"`
		}
		_ = json.Unmarshal(body, &payload)
		seenBodyEpoch = payload.RevokedEpoch

		respBody := []byte(`{"http_status":401,"is_error":true,"text":"{\"refused\":true,\"code\":\"token_revoked\"}","log_result":"refused:token_revoked","revoked_epoch":5}`)
		respTs := strconv.FormatInt(now.UnixMilli(), 10)
		w.Header().Set(channelHeaderTs, respTs)
		w.Header().Set(channelHeaderSig, signChannelResponse([]byte(testSecret), 200, respTs, respBody))
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write(respBody)
	}))
	defer ts.Close()

	client := newChannelClient(strings.TrimPrefix(ts.URL, "http://"), testSecret, store.SyncRevokedEpoch)
	client.clock = func() time.Time { return now }
	client.epochFn = store.RevokedEpoch

	res, err := client.CallTool(context.Background(), "phone_status", nil, "c1", []string{scopeRead})
	if err != nil {
		t.Fatalf("CallTool failed: %v", err)
	}
	if seenHeaderEpoch != "2" || seenBodyEpoch != 2 {
		t.Fatalf("expected sent revoked_epoch=2, got header=%q body=%d", seenHeaderEpoch, seenBodyEpoch)
	}
	if res.HTTPStatus != http.StatusUnauthorized || store.RevokedEpoch() != 5 {
		t.Fatalf("expected 401 and synced epoch=5, got status=%d epoch=%d", res.HTTPStatus, store.RevokedEpoch())
	}

	// Simulate daemon restart/reload: revoked_epoch must persist and never reset to 0.
	reloaded := newOAuthStore(stateFile, func() time.Time { return now })
	reloaded.SyncRevokedEpoch(0)
	if reloaded.RevokedEpoch() != 5 {
		t.Fatalf("expected persisted revoked_epoch=5 after reload, got %d", reloaded.RevokedEpoch())
	}

	// MCP handler maps channel 401 / refused:token_revoked to HTTP 401.
	status, _ := handleMCPObject(
		context.Background(),
		json.RawMessage(`{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"phone_status","arguments":{}}}`),
		"c1",
		[]string{scopeRead},
		client,
	)
	if status != http.StatusUnauthorized {
		t.Fatalf("expected HTTP 401 from MCP on revoked_epoch rejection, got %d", status)
	}
}

func TestPostAuthorizeOriginPolicyAndFirstTryToken(t *testing.T) {
	now := time.Unix(1700000000, 0)
	clock := func() time.Time { return now }

	cases := []struct {
		name         string
		origin       string
		secFetchSite string
		wantStatus   int
	}{
		{name: "null origin", origin: "null", wantStatus: http.StatusFound},
		{name: "funnel origin", origin: "https://phone.tail1234.ts.net", wantStatus: http.StatusFound},
		{name: "loopback origin", origin: "http://127.0.0.1:8765", wantStatus: http.StatusFound},
		{name: "absent origin", origin: "", wantStatus: http.StatusFound},
		{name: "foreign origin", origin: "https://evil.example", wantStatus: http.StatusForbidden},
		{name: "cross-site sec-fetch", origin: "https://phone.tail1234.ts.net", secFetchSite: "cross-site", wantStatus: http.StatusForbidden},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			store := newOAuthStore("", clock)
			bridge := &fakeBridge{
				state:       appState{PairingWindowOpen: true},
				pairingCode: "654321",
			}
			srv := newDaemonServer("phone.tail1234.ts.net", store, bridge, clock)

			regReq := httptest.NewRequest(http.MethodPost, "/oauth/register", strings.NewReader(`{
				"client_name": "Muse",
				"redirect_uris": ["https://muse.example/callback"],
				"scope": "phone:read phone:control"
			}`))
			regReq.Header.Set("Content-Type", "application/json")
			regRec := httptest.NewRecorder()
			srv.ServeHTTP(regRec, regReq)
			if regRec.Code != http.StatusCreated {
				t.Fatalf("register failed: %d", regRec.Code)
			}
			var regBody map[string]any
			_ = json.Unmarshal(regRec.Body.Bytes(), &regBody)
			clientID := regBody["client_id"].(string)

			verifier := "abcdefghijklmnopqrstuvwxyz0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"
			challenge := s256Challenge(verifier)
			form := url.Values{
				"client_id":             {clientID},
				"redirect_uri":          {"https://muse.example/callback"},
				"response_type":         {"code"},
				"scope":                 {"phone:read phone:control"},
				"state":                 {"s1"},
				"code_challenge":        {challenge},
				"code_challenge_method": {"S256"},
				"pairing_code":          {"654321"},
				"action":                {"approve"},
			}
			postReq := httptest.NewRequest(http.MethodPost, "/oauth/authorize", strings.NewReader(form.Encode()))
			postReq.Header.Set("Content-Type", "application/x-www-form-urlencoded")
			if tc.origin != "" {
				postReq.Header.Set("Origin", tc.origin)
			}
			if tc.secFetchSite != "" {
				postReq.Header.Set("Sec-Fetch-Site", tc.secFetchSite)
			}
			postRec := httptest.NewRecorder()
			srv.ServeHTTP(postRec, postReq)
			if postRec.Code != tc.wantStatus {
				t.Fatalf("got status %d, want %d (body=%s)", postRec.Code, tc.wantStatus, postRec.Body.String())
			}
			if tc.wantStatus == http.StatusFound {
				loc, _ := url.Parse(postRec.Header().Get("Location"))
				code := loc.Query().Get("code")
				tokForm := url.Values{
					"grant_type":    {"authorization_code"},
					"code":          {code},
					"client_id":     {clientID},
					"redirect_uri":  {"https://muse.example/callback"},
					"code_verifier": {verifier},
				}
				tokReq := httptest.NewRequest(http.MethodPost, "/oauth/token", strings.NewReader(tokForm.Encode()))
				tokReq.Header.Set("Content-Type", "application/x-www-form-urlencoded")
				tokRec := httptest.NewRecorder()
				srv.ServeHTTP(tokRec, tokReq)
				if tokRec.Code != http.StatusOK {
					t.Fatalf("first-try token failed (%d): %s", tokRec.Code, tokRec.Body.String())
				}
			}
		})
	}
}

func TestSuffixRoutingAndUnknownPaths404(t *testing.T) {
	store := newOAuthStore("", nil)
	bridge := &fakeBridge{state: appState{PairingWindowOpen: true}, pairingCode: "123456"}
	srv := newDaemonServer("phone.tail1234.ts.net", store, bridge, nil)

	// Any prefix ending in /oauth/token (with or without trailing slash) reaches token handler (never 404).
	for _, p := range []string{
		"/oauth/token",
		"/oauth/token/",
		"/mcp/oauth/token",
		"/mcp/oauth/token/",
		"/v1/oauth/token",
		"/api/muse/mcp/oauth/token/",
	} {
		req := httptest.NewRequest(http.MethodPost, p, strings.NewReader("grant_type=refresh_token&client_id=x&refresh_token=y"))
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		rec := httptest.NewRecorder()
		srv.ServeHTTP(rec, req)
		if rec.Code == http.StatusNotFound || strings.Contains(rec.Body.String(), "unknown path") {
			t.Fatalf("%s returned 404/unknown path: %d %s", p, rec.Code, rec.Body.String())
		}
	}

	// Prefixed /oauth/register, /oauth/authorize, /oauth/revoke, /mcp all reach their handlers (not 404).
	for _, tc := range []struct {
		method string
		path   string
		body   string
		ctype  string
	}{
		{http.MethodPost, "/v1/oauth/register/", `{"client_name":"Test","redirect_uris":["https://a.example/cb"]}`, "application/json"},
		{http.MethodGet, "/v1/oauth/authorize", "", ""},
		{http.MethodPost, "/v1/oauth/revoke/", "token=abc", "application/x-www-form-urlencoded"},
		{http.MethodPost, "/v1/mcp/", `{"jsonrpc":"2.0","id":1,"method":"ping"}`, "application/json"},
	} {
		req := httptest.NewRequest(tc.method, tc.path, strings.NewReader(tc.body))
		if tc.ctype != "" {
			req.Header.Set("Content-Type", tc.ctype)
		}
		rec := httptest.NewRecorder()
		srv.ServeHTTP(rec, req)
		if rec.Code == http.StatusNotFound || strings.Contains(rec.Body.String(), "unknown path") {
			t.Fatalf("%s %s returned 404/unknown path: %d %s", tc.method, tc.path, rec.Code, rec.Body.String())
		}
	}

	// Unknown paths must still return 404 unknown path.
	for _, p := range []string{"/unknown", "/oauth/unknown", "/v1/oauth/token/extra", "/mcp/extra"} {
		req := httptest.NewRequest(http.MethodPost, p, nil)
		rec := httptest.NewRecorder()
		srv.ServeHTTP(rec, req)
		if rec.Code != http.StatusNotFound || !strings.Contains(rec.Body.String(), "unknown path") {
			t.Fatalf("%s expected 404 unknown path, got %d %s", p, rec.Code, rec.Body.String())
		}
	}

	// Verify raw request logging recorded method + raw path without headers/body.
	srv.flushLogs()
	foundLog := false
	logs := bridge.snapshotLogs()
	for _, l := range logs {
		if l == "http_req:POST:/api/muse/mcp/oauth/token/" {
			foundLog = true
			break
		}
	}
	if !foundLog {
		t.Fatalf("expected raw http_req log entry, got %v", logs)
	}
}

func TestDroidPodTokenAndMCPCompat(t *testing.T) {
	now := time.Unix(1700000000, 0)
	clock := func() time.Time { return now }

	issueCode := func(t *testing.T) (*daemonServer, string, string, string) {
		t.Helper()
		store := newOAuthStore("", clock)
		bridge := &fakeBridge{state: appState{PairingWindowOpen: true}, pairingCode: "123456"}
		srv := newDaemonServer("phone.tail1234.ts.net", store, bridge, clock)

		regReq := httptest.NewRequest(http.MethodPost, "/oauth/register", strings.NewReader(`{
			"client_name": "Muse",
			"redirect_uris": ["https://muse.example/callback"]
		}`))
		regReq.Header.Set("Content-Type", "application/json")
		regRec := httptest.NewRecorder()
		srv.ServeHTTP(regRec, regReq)
		if regRec.Code != http.StatusCreated {
			t.Fatalf("register failed: %d", regRec.Code)
		}
		var regBody map[string]any
		_ = json.Unmarshal(regRec.Body.Bytes(), &regBody)
		clientID := regBody["client_id"].(string)

		verifier := "abcdefghijklmnopqrstuvwxyz0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"
		challenge := s256Challenge(verifier)
		form := url.Values{
			"client_id":             {clientID},
			"redirect_uri":          {"https://muse.example/callback"},
			"response_type":         {"code"},
			"scope":                 {"phone:read"},
			"code_challenge":        {challenge},
			"code_challenge_method": {"S256"},
			"pairing_code":          {"123456"},
			"action":                {"approve"},
		}
		postReq := httptest.NewRequest(http.MethodPost, "/oauth/authorize", strings.NewReader(form.Encode()))
		postReq.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		postRec := httptest.NewRecorder()
		srv.ServeHTTP(postRec, postReq)
		if postRec.Code != http.StatusFound {
			t.Fatalf("authorize failed: %d", postRec.Code)
		}
		loc, _ := url.Parse(postRec.Header().Get("Location"))
		return srv, clientID, loc.Query().Get("code"), verifier
	}

	// 1. Token without redirect_uri succeeds when PKCE S256 is valid.
	t.Run("token without redirect_uri", func(t *testing.T) {
		srv, clientID, code, verifier := issueCode(t)
		form := url.Values{
			"grant_type":    {"authorization_code"},
			"code":          {code},
			"client_id":     {clientID},
			"code_verifier": {verifier},
		}
		req := httptest.NewRequest(http.MethodPost, "/oauth/token", strings.NewReader(form.Encode()))
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		rec := httptest.NewRecorder()
		srv.ServeHTTP(rec, req)
		if rec.Code != http.StatusOK {
			t.Fatalf("expected 200, got %d: %s", rec.Code, rec.Body.String())
		}
	})

	// 1b. Token with mismatched redirect_uri is still rejected.
	t.Run("token with mismatched redirect_uri rejected", func(t *testing.T) {
		srv, clientID, code, verifier := issueCode(t)
		form := url.Values{
			"grant_type":    {"authorization_code"},
			"code":          {code},
			"client_id":     {clientID},
			"redirect_uri":  {"https://evil.example/callback"},
			"code_verifier": {verifier},
		}
		req := httptest.NewRequest(http.MethodPost, "/oauth/token", strings.NewReader(form.Encode()))
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		rec := httptest.NewRecorder()
		srv.ServeHTTP(rec, req)
		if rec.Code != http.StatusBadRequest {
			t.Fatalf("expected 400, got %d: %s", rec.Code, rec.Body.String())
		}
	})

	// 2. Token with application/json body succeeds.
	t.Run("token with JSON body", func(t *testing.T) {
		srv, clientID, code, verifier := issueCode(t)
		payload, _ := json.Marshal(map[string]string{
			"grant_type":    "authorization_code",
			"code":          code,
			"client_id":     clientID,
			"redirect_uri":  "https://muse.example/callback",
			"code_verifier": verifier,
		})
		req := httptest.NewRequest(http.MethodPost, "/oauth/token", strings.NewReader(string(payload)))
		req.Header.Set("Content-Type", "application/json")
		rec := httptest.NewRecorder()
		srv.ServeHTTP(rec, req)
		if rec.Code != http.StatusOK {
			t.Fatalf("expected 200 for JSON token, got %d: %s", rec.Code, rec.Body.String())
		}
	})

	// 3. Token without client_id takes client_id from auth code record.
	t.Run("token without client_id", func(t *testing.T) {
		srv, _, code, verifier := issueCode(t)
		form := url.Values{
			"grant_type":    {"authorization_code"},
			"code":          {code},
			"code_verifier": {verifier},
		}
		req := httptest.NewRequest(http.MethodPost, "/oauth/token", strings.NewReader(form.Encode()))
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		rec := httptest.NewRecorder()
		srv.ServeHTTP(rec, req)
		if rec.Code != http.StatusOK {
			t.Fatalf("expected 200 without client_id, got %d: %s", rec.Code, rec.Body.String())
		}
		var tok map[string]any
		_ = json.Unmarshal(rec.Body.Bytes(), &tok)
		access := tok["access_token"].(string)

		// 4. GET /mcp without auth -> 401; with auth -> 200 text/event-stream; DELETE /mcp -> 200.
		unauthGet := httptest.NewRequest(http.MethodGet, "/mcp", nil)
		unauthRec := httptest.NewRecorder()
		srv.ServeHTTP(unauthRec, unauthGet)
		if unauthRec.Code != http.StatusUnauthorized {
			t.Fatalf("GET /mcp unauth expected 401, got %d", unauthRec.Code)
		}

		ctx, cancel := context.WithCancel(context.Background())
		cancel() // cancel immediately after initial SSE write+flush
		getReq := httptest.NewRequest(http.MethodGet, "/mcp", nil).WithContext(ctx)
		getReq.Header.Set("Authorization", "Bearer "+access)
		getRec := httptest.NewRecorder()
		srv.ServeHTTP(getRec, getReq)
		if getRec.Code != http.StatusOK || !strings.Contains(getRec.Header().Get("Content-Type"), "text/event-stream") {
			t.Fatalf("GET /mcp expected 200 text/event-stream, got %d (%s)", getRec.Code, getRec.Header().Get("Content-Type"))
		}

		delReq := httptest.NewRequest(http.MethodDelete, "/mcp", nil)
		delReq.Header.Set("Authorization", "Bearer "+access)
		delReq.Header.Set("Origin", "https://muse.example")
		delRec := httptest.NewRecorder()
		srv.ServeHTTP(delRec, delReq)
		if delRec.Code != http.StatusOK {
			t.Fatalf("DELETE /mcp expected 200, got %d", delRec.Code)
		}
	})

	// 5. Empty redirect_uri= sent explicitly is rejected.
	t.Run("token with empty redirect_uri rejected", func(t *testing.T) {
		srv, clientID, code, verifier := issueCode(t)
		form := url.Values{
			"grant_type":    {"authorization_code"},
			"code":          {code},
			"client_id":     {clientID},
			"redirect_uri":  {""},
			"code_verifier": {verifier},
		}
		req := httptest.NewRequest(http.MethodPost, "/oauth/token", strings.NewReader(form.Encode()))
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		rec := httptest.NewRecorder()
		srv.ServeHTTP(rec, req)
		if rec.Code != http.StatusBadRequest {
			t.Fatalf("expected 400 for empty redirect_uri=, got %d", rec.Code)
		}
	})

	// 6. Missing or wrong PKCE verifier is rejected.
	t.Run("token with wrong PKCE verifier rejected", func(t *testing.T) {
		srv, clientID, code, _ := issueCode(t)
		form := url.Values{
			"grant_type":    {"authorization_code"},
			"code":          {code},
			"client_id":     {clientID},
			"code_verifier": {"wrong-verifier-0123456789abcdefghijklmnopqrstuvwxyz"},
		}
		req := httptest.NewRequest(http.MethodPost, "/oauth/token", strings.NewReader(form.Encode()))
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		rec := httptest.NewRecorder()
		srv.ServeHTTP(rec, req)
		if rec.Code != http.StatusBadRequest {
			t.Fatalf("expected 400 for wrong PKCE verifier, got %d", rec.Code)
		}
	})

	// 7. Confidential client omitting client_id and client_secret is rejected with 401 invalid_client.
	t.Run("confidential client without client_id and secret rejected", func(t *testing.T) {
		store := newOAuthStore("", clock)
		bridge := &fakeBridge{state: appState{PairingWindowOpen: true}, pairingCode: "123456"}
		srv := newDaemonServer("phone.tail1234.ts.net", store, bridge, clock)

		regReq := httptest.NewRequest(http.MethodPost, "/oauth/register", strings.NewReader(`{
			"client_name": "ConfClient",
			"redirect_uris": ["https://conf.example/callback"],
			"token_endpoint_auth_method": "client_secret_post"
		}`))
		regReq.Header.Set("Content-Type", "application/json")
		regRec := httptest.NewRecorder()
		srv.ServeHTTP(regRec, regReq)
		var regBody map[string]any
		_ = json.Unmarshal(regRec.Body.Bytes(), &regBody)
		clientID := regBody["client_id"].(string)

		verifier := "abcdefghijklmnopqrstuvwxyz0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"
		challenge := s256Challenge(verifier)
		authForm := url.Values{
			"client_id":             {clientID},
			"redirect_uri":          {"https://conf.example/callback"},
			"response_type":         {"code"},
			"scope":                 {"phone:read"},
			"code_challenge":        {challenge},
			"code_challenge_method": {"S256"},
			"pairing_code":          {"123456"},
			"action":                {"approve"},
		}
		authReq := httptest.NewRequest(http.MethodPost, "/oauth/authorize", strings.NewReader(authForm.Encode()))
		authReq.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		authRec := httptest.NewRecorder()
		srv.ServeHTTP(authRec, authReq)
		loc, _ := url.Parse(authRec.Header().Get("Location"))
		code := loc.Query().Get("code")

		tokForm := url.Values{
			"grant_type":    {"authorization_code"},
			"code":          {code},
			"code_verifier": {verifier},
		}
		tokReq := httptest.NewRequest(http.MethodPost, "/oauth/token", strings.NewReader(tokForm.Encode()))
		tokReq.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		tokRec := httptest.NewRecorder()
		srv.ServeHTTP(tokRec, tokReq)
		if tokRec.Code != http.StatusUnauthorized {
			t.Fatalf("expected 401 for confidential client without secret, got %d: %s", tokRec.Code, tokRec.Body.String())
		}
	})

	// 8. Replaying a confidential client's consumed code without secret returns 401 and keeps tokens valid.
	t.Run("confidential client code replay without secret returns 401 and keeps tokens valid", func(t *testing.T) {
		store := newOAuthStore("", clock)
		bridge := &fakeBridge{state: appState{PairingWindowOpen: true}, pairingCode: "123456"}
		srv := newDaemonServer("phone.tail1234.ts.net", store, bridge, clock)

		regReq := httptest.NewRequest(http.MethodPost, "/oauth/register", strings.NewReader(`{
			"client_name": "ConfClient",
			"redirect_uris": ["https://conf.example/callback"],
			"token_endpoint_auth_method": "client_secret_post"
		}`))
		regReq.Header.Set("Content-Type", "application/json")
		regRec := httptest.NewRecorder()
		srv.ServeHTTP(regRec, regReq)
		var regBody map[string]any
		_ = json.Unmarshal(regRec.Body.Bytes(), &regBody)
		clientID := regBody["client_id"].(string)
		clientSecret := regBody["client_secret"].(string)

		verifier := "abcdefghijklmnopqrstuvwxyz0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"
		challenge := s256Challenge(verifier)
		authForm := url.Values{
			"client_id":             {clientID},
			"redirect_uri":          {"https://conf.example/callback"},
			"response_type":         {"code"},
			"scope":                 {"phone:read"},
			"code_challenge":        {challenge},
			"code_challenge_method": {"S256"},
			"pairing_code":          {"123456"},
			"action":                {"approve"},
		}
		authReq := httptest.NewRequest(http.MethodPost, "/oauth/authorize", strings.NewReader(authForm.Encode()))
		authReq.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		authRec := httptest.NewRecorder()
		srv.ServeHTTP(authRec, authReq)
		loc, _ := url.Parse(authRec.Header().Get("Location"))
		code := loc.Query().Get("code")

		// Legitimate exchange with secret
		tokForm := url.Values{
			"grant_type":    {"authorization_code"},
			"code":          {code},
			"client_id":     {clientID},
			"client_secret": {clientSecret},
			"code_verifier": {verifier},
		}
		tokReq := httptest.NewRequest(http.MethodPost, "/oauth/token", strings.NewReader(tokForm.Encode()))
		tokReq.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		tokRec := httptest.NewRecorder()
		srv.ServeHTTP(tokRec, tokReq)
		if tokRec.Code != http.StatusOK {
			t.Fatalf("legit token failed: %d", tokRec.Code)
		}
		var tokBody map[string]any
		_ = json.Unmarshal(tokRec.Body.Bytes(), &tokBody)
		access := tokBody["access_token"].(string)

		// Unauthenticated replay of consumed code (no secret) -> 401, tokens stay valid!
		replayForm := url.Values{
			"grant_type":    {"authorization_code"},
			"code":          {code},
			"code_verifier": {verifier},
		}
		replayReq := httptest.NewRequest(http.MethodPost, "/oauth/token", strings.NewReader(replayForm.Encode()))
		replayReq.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		replayRec := httptest.NewRecorder()
		srv.ServeHTTP(replayRec, replayReq)
		if replayRec.Code != http.StatusUnauthorized {
			t.Fatalf("expected 401 for unauthenticated replay, got %d: %s", replayRec.Code, replayRec.Body.String())
		}

		// Existing access token must still work!
		mcpReq := httptest.NewRequest(http.MethodPost, "/mcp", strings.NewReader(`{"jsonrpc":"2.0","id":1,"method":"ping"}`))
		mcpReq.Header.Set("Authorization", "Bearer "+access)
		mcpRec := httptest.NewRecorder()
		srv.ServeHTTP(mcpRec, mcpReq)
		if mcpRec.Code != http.StatusOK {
			t.Fatalf("expected existing token to remain valid (200), got %d", mcpRec.Code)
		}
	})

	// 9. parseTokenParams rejects non-string JSON fields and oversized bodies.
	t.Run("token rejects non-string JSON and oversized body", func(t *testing.T) {
		srv, _, _, _ := issueCode(t)
		nonStrReq := httptest.NewRequest(http.MethodPost, "/oauth/token", strings.NewReader(`{"grant_type":123}`))
		nonStrReq.Header.Set("Content-Type", "application/json; charset=utf-8")
		nonStrRec := httptest.NewRecorder()
		srv.ServeHTTP(nonStrRec, nonStrReq)
		if nonStrRec.Code != http.StatusBadRequest {
			t.Fatalf("expected 400 for non-string JSON field, got %d", nonStrRec.Code)
		}

		bigBody := "grant_type=authorization_code&code=" + strings.Repeat("a", 70<<10)
		bigReq := httptest.NewRequest(http.MethodPost, "/oauth/token", strings.NewReader(bigBody))
		bigReq.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		bigRec := httptest.NewRecorder()
		srv.ServeHTTP(bigRec, bigReq)
		if bigRec.Code != http.StatusBadRequest {
			t.Fatalf("expected 400 for oversized token body, got %d", bigRec.Code)
		}
	})

	// 10. refresh_token without client_id succeeds for public client and returns 401 for confidential client without secret.
	t.Run("refresh_token without client_id", func(t *testing.T) {
		srv, _, code, verifier := issueCode(t)
		form := url.Values{
			"grant_type":    {"authorization_code"},
			"code":          {code},
			"code_verifier": {verifier},
		}
		req := httptest.NewRequest(http.MethodPost, "/oauth/token", strings.NewReader(form.Encode()))
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		rec := httptest.NewRecorder()
		srv.ServeHTTP(rec, req)
		if rec.Code != http.StatusOK {
			t.Fatalf("token failed: %d", rec.Code)
		}
		var tok map[string]any
		_ = json.Unmarshal(rec.Body.Bytes(), &tok)
		rt := tok["refresh_token"].(string)

		// Public client refresh without client_id -> 200
		refForm := url.Values{
			"grant_type":    {"refresh_token"},
			"refresh_token": {rt},
		}
		refReq := httptest.NewRequest(http.MethodPost, "/oauth/token", strings.NewReader(refForm.Encode()))
		refReq.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		refRec := httptest.NewRecorder()
		srv.ServeHTTP(refRec, refReq)
		if refRec.Code != http.StatusOK {
			t.Fatalf("public refresh without client_id expected 200, got %d: %s", refRec.Code, refRec.Body.String())
		}
		var rotated map[string]any
		_ = json.Unmarshal(refRec.Body.Bytes(), &rotated)
		newAccess := rotated["access_token"].(string)

		// Replaying old refresh token without client_id revokes the whole family (including newAccess).
		replayReq := httptest.NewRequest(http.MethodPost, "/oauth/token", strings.NewReader(refForm.Encode()))
		replayReq.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		replayRec := httptest.NewRecorder()
		srv.ServeHTTP(replayRec, replayReq)
		if replayRec.Code != http.StatusBadRequest {
			t.Fatalf("expected 400 on old refresh replay, got %d", replayRec.Code)
		}
		mcpReq := httptest.NewRequest(http.MethodPost, "/mcp", strings.NewReader(`{"jsonrpc":"2.0","id":1,"method":"ping"}`))
		mcpReq.Header.Set("Authorization", "Bearer "+newAccess)
		mcpRec := httptest.NewRecorder()
		srv.ServeHTTP(mcpRec, mcpReq)
		if mcpRec.Code != http.StatusUnauthorized {
			t.Fatalf("expected new access token to be revoked (401), got %d", mcpRec.Code)
		}
	})

	// 11. Confidential client replaying old refresh token without client_id and without secret returns 401 and keeps tokens valid.
	t.Run("confidential client old refresh replay without secret returns 401 and keeps tokens valid", func(t *testing.T) {
		store := newOAuthStore("", clock)
		bridge := &fakeBridge{state: appState{PairingWindowOpen: true}, pairingCode: "123456"}
		srv := newDaemonServer("phone.tail1234.ts.net", store, bridge, clock)

		regReq := httptest.NewRequest(http.MethodPost, "/oauth/register", strings.NewReader(`{
			"client_name": "ConfClient",
			"redirect_uris": ["https://conf.example/callback"],
			"token_endpoint_auth_method": "client_secret_post"
		}`))
		regReq.Header.Set("Content-Type", "application/json")
		regRec := httptest.NewRecorder()
		srv.ServeHTTP(regRec, regReq)
		var regBody map[string]any
		_ = json.Unmarshal(regRec.Body.Bytes(), &regBody)
		clientID := regBody["client_id"].(string)
		clientSecret := regBody["client_secret"].(string)

		verifier := "abcdefghijklmnopqrstuvwxyz0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"
		challenge := s256Challenge(verifier)
		authForm := url.Values{
			"client_id":             {clientID},
			"redirect_uri":          {"https://conf.example/callback"},
			"response_type":         {"code"},
			"scope":                 {"phone:read"},
			"code_challenge":        {challenge},
			"code_challenge_method": {"S256"},
			"pairing_code":          {"123456"},
			"action":                {"approve"},
		}
		authReq := httptest.NewRequest(http.MethodPost, "/oauth/authorize", strings.NewReader(authForm.Encode()))
		authReq.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		authRec := httptest.NewRecorder()
		srv.ServeHTTP(authRec, authReq)
		loc, _ := url.Parse(authRec.Header().Get("Location"))
		code := loc.Query().Get("code")

		tokForm := url.Values{
			"grant_type":    {"authorization_code"},
			"code":          {code},
			"client_id":     {clientID},
			"client_secret": {clientSecret},
			"code_verifier": {verifier},
		}
		tokReq := httptest.NewRequest(http.MethodPost, "/oauth/token", strings.NewReader(tokForm.Encode()))
		tokReq.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		tokRec := httptest.NewRecorder()
		srv.ServeHTTP(tokRec, tokReq)
		var tokBody map[string]any
		_ = json.Unmarshal(tokRec.Body.Bytes(), &tokBody)
		oldRT := tokBody["refresh_token"].(string)

		// Rotate legitimately
		rotForm := url.Values{
			"grant_type":    {"refresh_token"},
			"refresh_token": {oldRT},
			"client_id":     {clientID},
			"client_secret": {clientSecret},
		}
		rotReq := httptest.NewRequest(http.MethodPost, "/oauth/token", strings.NewReader(rotForm.Encode()))
		rotReq.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		rotRec := httptest.NewRecorder()
		srv.ServeHTTP(rotRec, rotReq)
		if rotRec.Code != http.StatusOK {
			t.Fatalf("legit refresh failed: %d", rotRec.Code)
		}
		var rotBody map[string]any
		_ = json.Unmarshal(rotRec.Body.Bytes(), &rotBody)
		newAccess := rotBody["access_token"].(string)

		// Unauthenticated replay of oldRT without client_id/secret -> 401, tokens stay valid!
		replayForm := url.Values{
			"grant_type":    {"refresh_token"},
			"refresh_token": {oldRT},
		}
		replayReq := httptest.NewRequest(http.MethodPost, "/oauth/token", strings.NewReader(replayForm.Encode()))
		replayReq.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		replayRec := httptest.NewRecorder()
		srv.ServeHTTP(replayRec, replayReq)
		if replayRec.Code != http.StatusUnauthorized {
			t.Fatalf("expected 401 on unauthenticated refresh replay, got %d: %s", replayRec.Code, replayRec.Body.String())
		}

		mcpReq := httptest.NewRequest(http.MethodPost, "/mcp", strings.NewReader(`{"jsonrpc":"2.0","id":1,"method":"ping"}`))
		mcpReq.Header.Set("Authorization", "Bearer "+newAccess)
		mcpRec := httptest.NewRecorder()
		srv.ServeHTTP(mcpRec, mcpReq)
		if mcpRec.Code != http.StatusOK {
			t.Fatalf("expected new access token to remain valid (200), got %d", mcpRec.Code)
		}
	})
}

func TestShortOAuthAliasesAndDiscoveryLog(t *testing.T) {
	now := time.Unix(1700000000, 0)
	clock := func() time.Time { return now }
	store := newOAuthStore("", clock)
	bridge := &fakeBridge{state: appState{PairingWindowOpen: true}, pairingCode: "123456"}
	srv := newDaemonServer("phone.tail1234.ts.net", store, bridge, clock)

	// 1. Discovery logs request + response before /token, and keeps /oauth/* endpoints unchanged.
	discReq := httptest.NewRequest(http.MethodGet, "/.well-known/oauth-authorization-server", nil)
	discRec := httptest.NewRecorder()
	srv.ServeHTTP(discRec, discReq)
	if discRec.Code != http.StatusOK {
		t.Fatalf("discovery status %d", discRec.Code)
	}
	var disc map[string]any
	_ = json.Unmarshal(discRec.Body.Bytes(), &disc)
	if disc["token_endpoint"] != "https://phone.tail1234.ts.net/oauth/token" {
		t.Fatalf("discovery token_endpoint changed: %v", disc["token_endpoint"])
	}

	// 2. /register alias
	regReq := httptest.NewRequest(http.MethodPost, "/register", strings.NewReader(`{
		"client_name": "MuseAlias",
		"redirect_uris": ["https://muse.example/callback"]
	}`))
	regReq.Header.Set("Content-Type", "application/json")
	regRec := httptest.NewRecorder()
	srv.ServeHTTP(regRec, regReq)
	if regRec.Code != http.StatusCreated {
		t.Fatalf("/register failed: %d %s", regRec.Code, regRec.Body.String())
	}
	var regBody map[string]any
	_ = json.Unmarshal(regRec.Body.Bytes(), &regBody)
	clientID := regBody["client_id"].(string)

	verifier := "abcdefghijklmnopqrstuvwxyz0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"
	challenge := s256Challenge(verifier)

	// 3. GET /authorize renders form with action="/authorize"
	q := url.Values{
		"client_id":             {clientID},
		"redirect_uri":          {"https://muse.example/callback"},
		"response_type":         {"code"},
		"scope":                 {"phone:read"},
		"code_challenge":        {challenge},
		"code_challenge_method": {"S256"},
	}
	getAuth := httptest.NewRequest(http.MethodGet, "/authorize?"+q.Encode(), nil)
	getAuthRec := httptest.NewRecorder()
	srv.ServeHTTP(getAuthRec, getAuth)
	if getAuthRec.Code != http.StatusOK || !strings.Contains(getAuthRec.Body.String(), `action="/authorize"`) {
		t.Fatalf("GET /authorize unexpected: %d", getAuthRec.Code)
	}

	// 4. POST /authorize enforces Origin and Sec-Fetch-Site guards
	form := url.Values{
		"client_id":             {clientID},
		"redirect_uri":          {"https://muse.example/callback"},
		"response_type":         {"code"},
		"scope":                 {"phone:read"},
		"code_challenge":        {challenge},
		"code_challenge_method": {"S256"},
		"pairing_code":          {"123456"},
		"action":                {"approve"},
	}
	foreignAuth := httptest.NewRequest(http.MethodPost, "/authorize", strings.NewReader(form.Encode()))
	foreignAuth.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	foreignAuth.Header.Set("Origin", "https://evil.example")
	foreignRec := httptest.NewRecorder()
	srv.ServeHTTP(foreignRec, foreignAuth)
	if foreignRec.Code != http.StatusForbidden {
		t.Fatalf("POST /authorize foreign origin expected 403, got %d", foreignRec.Code)
	}

	crossAuth := httptest.NewRequest(http.MethodPost, "/authorize", strings.NewReader(form.Encode()))
	crossAuth.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	crossAuth.Header.Set("Sec-Fetch-Site", "cross-site")
	crossRec := httptest.NewRecorder()
	srv.ServeHTTP(crossRec, crossAuth)
	if crossRec.Code != http.StatusForbidden {
		t.Fatalf("POST /authorize cross-site expected 403, got %d", crossRec.Code)
	}

	okAuth := httptest.NewRequest(http.MethodPost, "/authorize", strings.NewReader(form.Encode()))
	okAuth.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	okAuth.Header.Set("Origin", "https://phone.tail1234.ts.net")
	okAuthRec := httptest.NewRecorder()
	srv.ServeHTTP(okAuthRec, okAuth)
	if okAuthRec.Code != http.StatusFound {
		t.Fatalf("POST /authorize expected 302, got %d: %s", okAuthRec.Code, okAuthRec.Body.String())
	}
	loc, _ := url.Parse(okAuthRec.Header().Get("Location"))
	code := loc.Query().Get("code")

	// 5. POST /token alias
	tokForm := url.Values{
		"grant_type":    {"authorization_code"},
		"code":          {code},
		"code_verifier": {verifier},
	}
	tokReq := httptest.NewRequest(http.MethodPost, "/token", strings.NewReader(tokForm.Encode()))
	tokReq.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	tokRec := httptest.NewRecorder()
	srv.ServeHTTP(tokRec, tokReq)
	if tokRec.Code != http.StatusOK {
		t.Fatalf("POST /token expected 200, got %d: %s", tokRec.Code, tokRec.Body.String())
	}
	var tokBody map[string]any
	_ = json.Unmarshal(tokRec.Body.Bytes(), &tokBody)
	access := tokBody["access_token"].(string)

	// 6. POST /revoke alias
	revReq := httptest.NewRequest(http.MethodPost, "/revoke", strings.NewReader("token="+url.QueryEscape(access)))
	revReq.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	revRec := httptest.NewRecorder()
	srv.ServeHTTP(revRec, revReq)
	if revRec.Code != http.StatusOK {
		t.Fatalf("POST /revoke expected 200, got %d", revRec.Code)
	}
	mcpReq := httptest.NewRequest(http.MethodPost, "/mcp", strings.NewReader(`{"jsonrpc":"2.0","id":1,"method":"ping"}`))
	mcpReq.Header.Set("Authorization", "Bearer "+access)
	mcpRec := httptest.NewRecorder()
	srv.ServeHTTP(mcpRec, mcpReq)
	if mcpRec.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 after /revoke, got %d", mcpRec.Code)
	}

	// Verify discovery response log was recorded before /token log
	srv.flushLogs()
	discIdx, tokIdx := -1, -1
	logs := bridge.snapshotLogs()
	for i, l := range logs {
		if strings.HasPrefix(l, "discovery:GET:/.well-known/oauth-authorization-server->200:") && discIdx == -1 {
			discIdx = i
		}
		if l == "http_req:POST:/token" && tokIdx == -1 {
			tokIdx = i
		}
	}
	if discIdx == -1 || tokIdx == -1 || discIdx >= tokIdx {
		t.Fatalf("expected discovery log before /token log, got %v", logs)
	}
}

func TestLogQueueNonBlockingDropsWhenFullAndSkipsUnknownSpam(t *testing.T) {
	store := newOAuthStore("", nil)
	block := make(chan struct{})
	b := &blockingLogBridge{block: block}
	srv := newDaemonServer("phone.tail1234.ts.net", store, b, nil)
	defer srv.closeStreams()

	// Unknown-path spam must not be forwarded to the app channel.
	for i := 0; i < 10; i++ {
		req := httptest.NewRequest(http.MethodGet, "/evil-scan-"+strconv.Itoa(i), nil)
		rec := httptest.NewRecorder()
		srv.ServeHTTP(rec, req)
		if rec.Code != http.StatusNotFound {
			t.Fatalf("expected 404, got %d", rec.Code)
		}
	}
	if got := srv.logDropped.Load(); got != 0 {
		t.Fatalf("expected 0 dropped for unknown paths, got %d", got)
	}

	// Enqueue more than logQueueSize while worker is blocked: must never block and must count drops.
	for i := 0; i < logQueueSize+20; i++ {
		srv.enqueueLog("http_req", "GET", "/.well-known/oauth-protected-resource")
	}
	close(block)
	srv.flushLogs()
	if srv.logDropped.Load() == 0 {
		t.Fatalf("expected dropped log count > 0 when queue full")
	}
}

type blockingLogBridge struct {
	fakeBridge
	block chan struct{}
}

func (b *blockingLogBridge) LogOperation(ctx context.Context, tool, clientID, result string) {
	<-b.block
	b.fakeBridge.LogOperation(ctx, tool, clientID, result)
}
