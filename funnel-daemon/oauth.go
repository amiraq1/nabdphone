package main

import (
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"syscall"
	"time"
	"unicode"
)

const (
	scopeRead    = "phone:read"
	scopeControl = "phone:control"

	accessTokenTTL       = 10 * time.Minute
	refreshTokenTTL      = 30 * 24 * time.Hour
	authCodeTTL          = 2 * time.Minute
	unactivatedClientTTL = 15 * time.Minute
	maxClients           = 20

	maxClientNameLen   = 64
	maxRedirectURICount = 4
)

var errDirSync = errors.New("sync oauth state dir")

var supportedAuthMethods = []string{"none", "client_secret_post", "client_secret_basic"}

var pkceChallengeRe = regexp.MustCompile(`^[A-Za-z0-9\-_]{43,128}$`)
var pkceVerifierRe = regexp.MustCompile(`^[A-Za-z0-9\-._~]{43,128}$`)

type clientRecord struct {
	ClientID                string   `json:"client_id"`
	Name                    string   `json:"name"`
	RedirectURIs            []string `json:"redirect_uris"`
	Scope                   string   `json:"scope"`
	SecretHash              string   `json:"secret_hash,omitempty"`
	CreatedAtMs             int64    `json:"created_at_ms"`
	Activated               bool     `json:"activated"`
	TokenEndpointAuthMethod string   `json:"token_endpoint_auth_method"`
}

func (c clientRecord) isPublic() bool {
	return c.TokenEndpointAuthMethod == "none"
}

type tokenRecord struct {
	TokenHash      string `json:"token_hash"`
	ClientID       string `json:"client_id"`
	Scope          string `json:"scope"`
	Kind           string `json:"kind"` // "access" | "refresh"
	IssuedAtMs     int64  `json:"issued_at_ms"`
	ExpiresAtMs    int64  `json:"expires_at_ms"`
	FamilyID       string `json:"family_id"`
	Revoked        bool   `json:"revoked,omitempty"`
	ReplacedByHash string `json:"replaced_by_hash,omitempty"`
}

type codeRecord struct {
	CodeHash         string `json:"code_hash"`
	ClientID         string `json:"client_id"`
	RedirectURI      string `json:"redirect_uri"`
	Scope            string `json:"scope"`
	CodeChallenge    string `json:"code_challenge"`
	IssuedAtMs       int64  `json:"issued_at_ms"`
	ExpiresAtMs      int64  `json:"expires_at_ms"`
	Used             bool   `json:"used,omitempty"`
	PairingSessionID string `json:"pairing_session_id,omitempty"`
}

type consumedCode struct {
	CodeHash    string `json:"code_hash"`
	ClientID    string `json:"client_id,omitempty"`
	FamilyID    string `json:"family_id"`
	ExpiresAtMs int64  `json:"expires_at_ms"`
}

type persistedOAuthState struct {
	Version      int                     `json:"version"`
	RevokedEpoch int64                   `json:"revoked_epoch"`
	Clients      map[string]clientRecord `json:"clients"`
	Tokens       map[string]tokenRecord  `json:"tokens"`
	Consumed     map[string]consumedCode `json:"consumed,omitempty"`
}

type oauthStore struct {
	mu                sync.Mutex
	stateFile         string
	revokedEpoch      int64
	requireEpochSync  bool
	epochSynced       bool
	epochPersistDirty bool
	tombstoneLocked   bool
	clients           map[string]clientRecord
	tokens            map[string]tokenRecord
	codes             map[string]codeRecord
	consumed          map[string]consumedCode
	clock             func() time.Time
	saveStageHook     func(stage string) error
}

func newOAuthStore(stateFile string, clock func() time.Time) *oauthStore {
	if clock == nil {
		clock = time.Now
	}
	s := &oauthStore{
		stateFile: stateFile,
		clients:   make(map[string]clientRecord),
		tokens:    make(map[string]tokenRecord),
		codes:     make(map[string]codeRecord),
		consumed:  make(map[string]consumedCode),
		clock:     clock,
	}
	s.loadLocked()
	if s.tombstoneLocked {
		s.clients = make(map[string]clientRecord)
		s.tokens = make(map[string]tokenRecord)
		s.consumed = make(map[string]consumedCode)
		if err := s.saveLocked(); err != nil {
			log.Printf("oauth_tombstone_recovery_failed err=%v", err)
		}
	}
	return s
}

func (s *oauthStore) revocationTombstonePath() string {
	if s.stateFile == "" {
		return ""
	}
	return s.stateFile + ".revoked-lock"
}

func (s *oauthStore) loadLocked() {
	if s.stateFile == "" {
		return
	}
	if tomb := s.revocationTombstonePath(); tomb != "" {
		if _, err := os.Stat(tomb); err == nil {
			s.tombstoneLocked = true
			log.Printf("oauth_tombstone_lock_active file=%s", tomb)
		} else if !errors.Is(err, os.ErrNotExist) {
			s.tombstoneLocked = true
			log.Printf("oauth_tombstone_stat_failed file=%s err=%v", tomb, err)
		}
	}
	b, err := os.ReadFile(s.stateFile)
	if err != nil {
		return
	}
	var st persistedOAuthState
	if err := json.Unmarshal(b, &st); err != nil {
		return
	}
	s.revokedEpoch = st.RevokedEpoch
	if st.Clients != nil {
		s.clients = st.Clients
	}
	if st.Tokens != nil {
		s.tokens = st.Tokens
	}
	if st.Consumed != nil {
		s.consumed = st.Consumed
	}
}

func syncDir(dir string) error {
	d, err := os.Open(dir)
	if err != nil {
		return err
	}
	defer d.Close()
	if err := d.Sync(); err != nil && !errors.Is(err, syscall.EINVAL) && !errors.Is(err, syscall.ENOTSUP) {
		return err
	}
	return nil
}

func (s *oauthStore) checkSaveStage(stage string) error {
	if s.saveStageHook != nil {
		return s.saveStageHook(stage)
	}
	return nil
}

func (s *oauthStore) writeRevocationTombstoneLocked() error {
	tomb := s.revocationTombstonePath()
	if tomb == "" {
		return nil
	}
	f, err := os.OpenFile(tomb, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600)
	if err != nil {
		return err
	}
	if _, err := f.WriteString("revoked\n"); err != nil {
		_ = f.Close()
		return err
	}
	if err := f.Sync(); err != nil {
		_ = f.Close()
		return err
	}
	if err := f.Close(); err != nil {
		return err
	}
	return syncDir(filepath.Dir(tomb))
}

func (s *oauthStore) saveLocked() error {
	if s.stateFile == "" {
		return nil
	}
	st := persistedOAuthState{
		Version:      1,
		RevokedEpoch: s.revokedEpoch,
		Clients:      s.clients,
		Tokens:       s.tokens,
		Consumed:     s.consumed,
	}
	if err := s.checkSaveStage("marshal"); err != nil {
		return fmt.Errorf("marshal oauth state: %w", err)
	}
	b, err := json.Marshal(st)
	if err != nil {
		return fmt.Errorf("marshal oauth state: %w", err)
	}
	dir := filepath.Dir(s.stateFile)
	if err := s.checkSaveStage("mkdir"); err != nil {
		return fmt.Errorf("create oauth state dir: %w", err)
	}
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return fmt.Errorf("create oauth state dir: %w", err)
	}
	if err := s.checkSaveStage("create_temp"); err != nil {
		return fmt.Errorf("create temp oauth state: %w", err)
	}
	tmp, err := os.CreateTemp(dir, ".oauth-state-*.tmp")
	if err != nil {
		return fmt.Errorf("create temp oauth state: %w", err)
	}
	tmpName := tmp.Name()
	cleanup := true
	defer func() {
		if cleanup {
			_ = os.Remove(tmpName)
		}
	}()

	if err := s.checkSaveStage("write"); err != nil {
		_ = tmp.Close()
		return fmt.Errorf("write temp oauth state: %w", err)
	}
	if _, err := tmp.Write(b); err != nil {
		_ = tmp.Close()
		return fmt.Errorf("write temp oauth state: %w", err)
	}
	if err := s.checkSaveStage("chmod"); err != nil {
		_ = tmp.Close()
		return fmt.Errorf("chmod temp oauth state: %w", err)
	}
	if err := tmp.Chmod(0o600); err != nil {
		_ = tmp.Close()
		return fmt.Errorf("chmod temp oauth state: %w", err)
	}
	if err := s.checkSaveStage("sync"); err != nil {
		_ = tmp.Close()
		return fmt.Errorf("sync temp oauth state: %w", err)
	}
	if err := tmp.Sync(); err != nil {
		_ = tmp.Close()
		return fmt.Errorf("sync temp oauth state: %w", err)
	}
	if err := s.checkSaveStage("close"); err != nil {
		_ = tmp.Close()
		return fmt.Errorf("close temp oauth state: %w", err)
	}
	if err := tmp.Close(); err != nil {
		return fmt.Errorf("close temp oauth state: %w", err)
	}
	if err := s.checkSaveStage("rename"); err != nil {
		return fmt.Errorf("rename oauth state: %w", err)
	}
	if err := os.Rename(tmpName, s.stateFile); err != nil {
		return fmt.Errorf("rename oauth state: %w", err)
	}
	cleanup = false
	if err := s.checkSaveStage("dir_sync"); err != nil {
		return fmt.Errorf("%w: %v", errDirSync, err)
	}
	if err := syncDir(dir); err != nil {
		return fmt.Errorf("%w: %v", errDirSync, err)
	}
	if tomb := s.revocationTombstonePath(); tomb != "" {
		if err := os.Remove(tomb); err != nil && !errors.Is(err, os.ErrNotExist) {
			log.Printf("oauth_tombstone_remove_failed file=%s err=%v", tomb, err)
		}
	}
	s.tombstoneLocked = false
	s.epochPersistDirty = false
	return nil
}

func sha256Hex(raw string) string {
	sum := sha256.Sum256([]byte(raw))
	return hex.EncodeToString(sum[:])
}

func randomToken() string {
	b := make([]byte, 32)
	_, _ = rand.Read(b)
	return base64.RawURLEncoding.EncodeToString(b)
}

func randomID() string {
	b := make([]byte, 16)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

func parseScopes(raw string) []string {
	parts := strings.Fields(raw)
	seen := make(map[string]bool)
	var out []string
	for _, p := range parts {
		if !seen[p] {
			seen[p] = true
			out = append(out, p)
		}
	}
	return out
}

func withReadScope(scopes []string) []string {
	hasRead := false
	for _, s := range scopes {
		if s == scopeRead {
			hasRead = true
			break
		}
	}
	if hasRead {
		return scopes
	}
	return append([]string{scopeRead}, scopes...)
}

func validateScopes(scopes []string) string {
	for _, s := range scopes {
		if s != scopeRead && s != scopeControl {
			return "invalid_scope"
		}
	}
	return ""
}

func hasScope(scopes []string, target string) bool {
	for _, s := range scopes {
		if s == target {
			return true
		}
	}
	return false
}

func cleanClientName(raw string) string {
	var b strings.Builder
	for _, r := range raw {
		if unicode.IsControl(r) || r == '\u2028' || r == '\u2029' ||
			r == '\u061C' || r == '\u200E' || r == '\u200F' ||
			(r >= '\u202A' && r <= '\u202E') || (r >= '\u2066' && r <= '\u2069') {
			continue
		}
		b.WriteRune(r)
	}
	return strings.TrimSpace(b.String())
}

func isValidRedirectURI(raw string) bool {
	if raw == "" || strings.Contains(raw, "#") {
		return false
	}
	u, err := url.Parse(raw)
	if err != nil || !u.IsAbs() {
		return false
	}
	scheme := strings.ToLower(u.Scheme)
	host := strings.ToLower(u.Hostname())
	switch scheme {
	case "https":
		return host != ""
	case "http":
		return host == "127.0.0.1" || host == "localhost" || host == "::1"
	default:
		return false
	}
}

func isValidCodeChallenge(c string) bool {
	return pkceChallengeRe.MatchString(c)
}

func verifyPKCES256(verifier, challenge string) bool {
	if !pkceVerifierRe.MatchString(verifier) || !pkceChallengeRe.MatchString(challenge) {
		return false
	}
	sum := sha256.Sum256([]byte(verifier))
	computed := base64.RawURLEncoding.EncodeToString(sum[:])
	return subtle.ConstantTimeCompare([]byte(computed), []byte(challenge)) == 1
}

func (s *oauthStore) pruneExpiredLocked(nowMs int64) {
	for k, c := range s.codes {
		if nowMs >= c.ExpiresAtMs {
			delete(s.codes, k)
		}
	}
	for k, c := range s.consumed {
		if nowMs >= c.ExpiresAtMs {
			delete(s.consumed, k)
		}
	}
	for k, t := range s.tokens {
		if nowMs >= t.ExpiresAtMs {
			delete(s.tokens, k)
		}
	}
	for k, c := range s.clients {
		if !c.Activated && nowMs-c.CreatedAtMs >= unactivatedClientTTL.Milliseconds() {
			delete(s.clients, k)
		}
	}
}

// SetEpochSyncRequired marks whether the store must complete an initial
// revoked_epoch sync with the app before pre-loaded state is accepted.
func (s *oauthStore) SetEpochSyncRequired(required bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.requireEpochSync = required
	if !required {
		s.epochSynced = true
	}
}

func (s *oauthStore) isEpochLockedLocked() bool {
	return s.tombstoneLocked || (s.requireEpochSync && !s.epochSynced)
}

func (s *oauthStore) SyncRevokedEpoch(epoch int64) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if epoch < 0 {
		return nil
	}
	if epoch > s.revokedEpoch || s.epochPersistDirty || s.tombstoneLocked {
		if epoch > s.revokedEpoch {
			s.revokedEpoch = epoch
		}
		s.clients = make(map[string]clientRecord)
		s.tokens = make(map[string]tokenRecord)
		s.codes = make(map[string]codeRecord)
		s.consumed = make(map[string]consumedCode)
		if err := s.saveLocked(); err != nil {
			s.epochPersistDirty = true
			if tombErr := s.writeRevocationTombstoneLocked(); tombErr != nil {
				log.Printf("oauth_tombstone_write_failed op=sync_epoch err=%v", tombErr)
			}
			log.Printf("oauth_sync_epoch_persist_failed epoch=%d err=%v", epoch, err)
			return err
		}
		s.epochPersistDirty = false
	}
	s.epochSynced = true
	return nil
}

func (s *oauthStore) RevokeAll() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.revokedEpoch++
	s.clients = make(map[string]clientRecord)
	s.tokens = make(map[string]tokenRecord)
	s.codes = make(map[string]codeRecord)
	s.consumed = make(map[string]consumedCode)
	if err := s.saveLocked(); err != nil {
		if tombErr := s.writeRevocationTombstoneLocked(); tombErr != nil {
			log.Printf("oauth_tombstone_write_failed op=revoke_all err=%v", tombErr)
		}
		log.Printf("oauth_revoke_all_persist_failed epoch=%d err=%v", s.revokedEpoch, err)
		return err
	}
	return nil
}

type registerResult struct {
	Client                clientRecord
	ClientSecret          string
	TokenEndpointAuthMethod string
	ErrCode               string
	ErrDesc               string
}

func (s *oauthStore) RegisterClient(name string, redirectURIs []string, scopeStr string, authMethod string) registerResult {
	s.mu.Lock()
	defer s.mu.Unlock()

	nowMs := s.clock().UnixMilli()
	s.pruneExpiredLocked(nowMs)

	if len(s.clients) >= maxClients {
		return registerResult{ErrCode: "invalid_client_metadata", ErrDesc: "client limit reached"}
	}
	cleaned := cleanClientName(name)
	if cleaned == "" {
		cleaned = "MCP client"
	}
	if len([]rune(cleaned)) > maxClientNameLen {
		return registerResult{ErrCode: "invalid_client_metadata", ErrDesc: "client_name too long"}
	}
	if len(redirectURIs) == 0 || len(redirectURIs) > maxRedirectURICount {
		return registerResult{ErrCode: "invalid_redirect_uri", ErrDesc: "1 to 4 redirect_uris are required"}
	}
	for _, u := range redirectURIs {
		if !isValidRedirectURI(u) {
			return registerResult{ErrCode: "invalid_redirect_uri", ErrDesc: "invalid redirect_uri"}
		}
	}
	method := strings.TrimSpace(authMethod)
	if method == "" {
		method = "none" // Public client by default
	}
	supported := false
	for _, m := range supportedAuthMethods {
		if m == method {
			supported = true
			break
		}
	}
	if !supported {
		return registerResult{ErrCode: "invalid_client_metadata", ErrDesc: "unsupported token_endpoint_auth_method"}
	}

	scopes := withReadScope(parseScopes(scopeStr))
	if errCode := validateScopes(scopes); errCode != "" {
		return registerResult{ErrCode: errCode, ErrDesc: "unsupported scope"}
	}

	clientID := randomID()
	var secret, secretHash string
	if method != "none" {
		secret = randomToken()
		secretHash = sha256Hex(secret)
	}
	rec := clientRecord{
		ClientID:                clientID,
		Name:                    cleaned,
		RedirectURIs:            append([]string(nil), redirectURIs...),
		Scope:                   strings.Join(scopes, " "),
		SecretHash:              secretHash,
		CreatedAtMs:             nowMs,
		Activated:               false,
		TokenEndpointAuthMethod: method,
	}
	s.clients[clientID] = rec
	if err := s.saveLocked(); err != nil {
		if errors.Is(err, errDirSync) {
			log.Printf("oauth_register_dir_sync_warning client_id=%s err=%v", clientID, err)
		} else {
			delete(s.clients, clientID)
			log.Printf("oauth_register_persist_failed client_id=%s err=%v", clientID, err)
			return registerResult{ErrCode: "server_error", ErrDesc: "failed to persist client registration"}
		}
	}
	return registerResult{
		Client:                  rec,
		ClientSecret:            secret,
		TokenEndpointAuthMethod: method,
	}
}

func (s *oauthStore) GetClient(clientID string) (clientRecord, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.isEpochLockedLocked() {
		return clientRecord{}, false
	}
	s.pruneExpiredLocked(s.clock().UnixMilli())
	c, ok := s.clients[clientID]
	return c, ok
}

func (s *oauthStore) CreateAuthorizationCode(clientID, redirectURI, scope, codeChallenge, pairingSessionID string) (string, string, string) {
	s.mu.Lock()
	defer s.mu.Unlock()

	nowMs := s.clock().UnixMilli()
	s.pruneExpiredLocked(nowMs)

	c, ok := s.clients[clientID]
	if !ok {
		return "", "invalid_client", "unknown client"
	}
	matchedURI := false
	for _, u := range c.RedirectURIs {
		if u == redirectURI {
			matchedURI = true
			break
		}
	}
	if !matchedURI {
		return "", "invalid_request", "redirect_uri mismatch"
	}
	if !isValidCodeChallenge(codeChallenge) {
		return "", "invalid_request", "invalid code_challenge"
	}

	code := randomToken()
	codeHash := sha256Hex(code)
	s.codes[codeHash] = codeRecord{
		CodeHash:         codeHash,
		ClientID:         clientID,
		RedirectURI:      redirectURI,
		Scope:            scope,
		CodeChallenge:    codeChallenge,
		IssuedAtMs:       nowMs,
		ExpiresAtMs:      nowMs + authCodeTTL.Milliseconds(),
		PairingSessionID: pairingSessionID,
	}
	return code, "", ""
}

func (s *oauthStore) InvalidateAuthorizationCode(code string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	delete(s.codes, sha256Hex(code))
}

func (s *oauthStore) InvalidatePendingCodes() {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.codes = make(map[string]codeRecord)
}

func (s *oauthStore) verifyClientAuthLocked(clientID, secret, presentedMethod string) bool {
	c, ok := s.clients[clientID]
	if !ok {
		return false
	}
	if presentedMethod == "" {
		if secret == "" {
			presentedMethod = "none"
		} else {
			presentedMethod = "client_secret_post"
		}
	}
	if presentedMethod != c.TokenEndpointAuthMethod {
		return false
	}
	if c.isPublic() {
		return secret == ""
	}
	if secret == "" || c.SecretHash == "" {
		return false
	}
	return subtle.ConstantTimeCompare([]byte(sha256Hex(secret)), []byte(c.SecretHash)) == 1
}

func (s *oauthStore) revokeFamilyLocked(familyID string) {
	for k, t := range s.tokens {
		if t.FamilyID == familyID {
			t.Revoked = true
			s.tokens[k] = t
		}
	}
}

func (s *oauthStore) issueTokenPairLocked(clientID, scope, familyID string, nowMs int64) (string, string) {
	access := randomToken()
	accessHash := sha256Hex(access)
	s.tokens[accessHash] = tokenRecord{
		TokenHash:   accessHash,
		ClientID:    clientID,
		Scope:       scope,
		Kind:        "access",
		IssuedAtMs:  nowMs,
		ExpiresAtMs: nowMs + accessTokenTTL.Milliseconds(),
		FamilyID:    familyID,
	}
	refresh := randomToken()
	refreshHash := sha256Hex(refresh)
	s.tokens[refreshHash] = tokenRecord{
		TokenHash:   refreshHash,
		ClientID:    clientID,
		Scope:       scope,
		Kind:        "refresh",
		IssuedAtMs:  nowMs,
		ExpiresAtMs: nowMs + refreshTokenTTL.Milliseconds(),
		FamilyID:    familyID,
	}
	return access, refresh
}

type tokenResult struct {
	AccessToken  string
	RefreshToken string
	ClientID     string
	Scope        string
	ExpiresIn    int64
	ErrCode      string
	ErrDesc      string
}

func (s *oauthStore) CodePairingSession(code string) string {
	s.mu.Lock()
	defer s.mu.Unlock()
	rec, ok := s.codes[sha256Hex(code)]
	if !ok {
		return ""
	}
	return rec.PairingSessionID
}

func (s *oauthStore) ExchangeAuthorizationCode(code, clientID, redirectURI string, redirectSent bool, codeVerifier, clientSecret, authMethod string) tokenResult {
	s.mu.Lock()
	defer s.mu.Unlock()

	if s.isEpochLockedLocked() {
		return tokenResult{ErrCode: "temporarily_unavailable", ErrDesc: "oauth state not synced"}
	}

	nowMs := s.clock().UnixMilli()
	s.pruneExpiredLocked(nowMs)

	codeHash := sha256Hex(code)
	prev, replayed := s.consumed[codeHash]
	rec, ok := s.codes[codeHash]
	if clientID == "" {
		if ok {
			clientID = rec.ClientID
		} else if replayed {
			clientID = prev.ClientID
		}
	}
	if clientID == "" || !s.verifyClientAuthLocked(clientID, clientSecret, authMethod) {
		return tokenResult{ErrCode: "invalid_client", ErrDesc: "client authentication failed"}
	}
	if replayed {
		if prev.ClientID == "" || prev.ClientID == clientID {
			s.revokeFamilyLocked(prev.FamilyID)
			if err := s.saveLocked(); err != nil {
				if tombErr := s.writeRevocationTombstoneLocked(); tombErr != nil {
					log.Printf("oauth_tombstone_write_failed op=code_replay err=%v", tombErr)
				}
				log.Printf("oauth_replay_revoke_persist_failed client_id=%s err=%v", clientID, err)
			}
		}
		return tokenResult{ErrCode: "invalid_grant", ErrDesc: "authorization code already used"}
	}
	if !ok || rec.Used || nowMs >= rec.ExpiresAtMs {
		return tokenResult{ErrCode: "invalid_grant", ErrDesc: "invalid or expired authorization code"}
	}
	if rec.ClientID != clientID {
		return tokenResult{ErrCode: "invalid_grant", ErrDesc: "client_id mismatch"}
	}
	if redirectSent && rec.RedirectURI != redirectURI {
		return tokenResult{ErrCode: "invalid_grant", ErrDesc: "redirect_uri mismatch"}
	}
	if !verifyPKCES256(codeVerifier, rec.CodeChallenge) {
		return tokenResult{ErrCode: "invalid_grant", ErrDesc: "PKCE verification failed"}
	}

	delete(s.codes, codeHash)
	familyID := randomID()
	s.consumed[codeHash] = consumedCode{
		CodeHash:    codeHash,
		ClientID:    clientID,
		FamilyID:    familyID,
		ExpiresAtMs: nowMs + authCodeTTL.Milliseconds(),
	}
	prevClient, hadClient := s.clients[clientID]
	if hadClient && !prevClient.Activated {
		c := prevClient
		c.Activated = true
		s.clients[clientID] = c
	}
	access, refresh := s.issueTokenPairLocked(clientID, rec.Scope, familyID, nowMs)
	if err := s.saveLocked(); err != nil {
		if errors.Is(err, errDirSync) {
			log.Printf("oauth_exchange_dir_sync_warning client_id=%s err=%v", clientID, err)
		} else {
			delete(s.tokens, sha256Hex(access))
			delete(s.tokens, sha256Hex(refresh))
			if hadClient && !prevClient.Activated {
				s.clients[clientID] = prevClient
			}
			log.Printf("oauth_exchange_persist_failed client_id=%s err=%v", clientID, err)
			return tokenResult{ErrCode: "server_error", ErrDesc: "failed to persist issued tokens"}
		}
	}
	return tokenResult{
		AccessToken:  access,
		RefreshToken: refresh,
		ClientID:     clientID,
		Scope:        rec.Scope,
		ExpiresIn:    int64(accessTokenTTL.Seconds()),
	}
}

func (s *oauthStore) RotateRefreshToken(refreshToken, clientID, clientSecret, authMethod string) tokenResult {
	s.mu.Lock()
	defer s.mu.Unlock()

	if s.isEpochLockedLocked() {
		return tokenResult{ErrCode: "temporarily_unavailable", ErrDesc: "oauth state not synced"}
	}

	nowMs := s.clock().UnixMilli()
	s.pruneExpiredLocked(nowMs)

	hash := sha256Hex(refreshToken)
	rec, ok := s.tokens[hash]
	if clientID == "" && ok && rec.Kind == "refresh" {
		clientID = rec.ClientID
	}
	if clientID == "" || !s.verifyClientAuthLocked(clientID, clientSecret, authMethod) {
		return tokenResult{ErrCode: "invalid_client", ErrDesc: "client authentication failed"}
	}
	if !ok || rec.Kind != "refresh" {
		return tokenResult{ErrCode: "invalid_grant", ErrDesc: "invalid refresh token"}
	}
	if rec.Revoked || rec.ReplacedByHash != "" {
		s.revokeFamilyLocked(rec.FamilyID)
		if err := s.saveLocked(); err != nil {
			if tombErr := s.writeRevocationTombstoneLocked(); tombErr != nil {
				log.Printf("oauth_tombstone_write_failed op=refresh_replay err=%v", tombErr)
			}
			log.Printf("oauth_refresh_replay_revoke_persist_failed client_id=%s err=%v", clientID, err)
		}
		return tokenResult{ErrCode: "invalid_grant", ErrDesc: "refresh token revoked or replayed"}
	}
	if rec.ClientID != clientID || nowMs >= rec.ExpiresAtMs {
		return tokenResult{ErrCode: "invalid_grant", ErrDesc: "refresh token expired or client mismatch"}
	}

	prevRec := rec
	access, nextRefresh := s.issueTokenPairLocked(clientID, rec.Scope, rec.FamilyID, nowMs)
	rec.Revoked = true
	rec.ReplacedByHash = sha256Hex(nextRefresh)
	s.tokens[hash] = rec
	if err := s.saveLocked(); err != nil {
		if errors.Is(err, errDirSync) {
			log.Printf("oauth_rotate_dir_sync_warning client_id=%s err=%v", clientID, err)
		} else {
			delete(s.tokens, sha256Hex(access))
			delete(s.tokens, sha256Hex(nextRefresh))
			s.tokens[hash] = prevRec
			log.Printf("oauth_rotate_persist_failed client_id=%s err=%v", clientID, err)
			return tokenResult{ErrCode: "server_error", ErrDesc: "failed to persist rotated tokens"}
		}
	}
	return tokenResult{
		AccessToken:  access,
		RefreshToken: nextRefresh,
		ClientID:     clientID,
		Scope:        rec.Scope,
		ExpiresIn:    int64(accessTokenTTL.Seconds()),
	}
}

func (s *oauthStore) ValidateAccessToken(token string) (clientID string, scope string, ok bool, reason string) {
	s.mu.Lock()
	defer s.mu.Unlock()

	if s.isEpochLockedLocked() {
		return "", "", false, "epoch_not_synced"
	}

	nowMs := s.clock().UnixMilli()
	hash := sha256Hex(token)
	rec, exists := s.tokens[hash]
	if !exists || rec.Kind != "access" {
		return "", "", false, "unknown_token"
	}
	if rec.Revoked {
		return "", "", false, "revoked_token"
	}
	if nowMs >= rec.ExpiresAtMs {
		return "", "", false, "expired_token"
	}
	if _, clientExists := s.clients[rec.ClientID]; !clientExists {
		return "", "", false, "unknown_client"
	}
	return rec.ClientID, rec.Scope, true, ""
}

func (s *oauthStore) RevokeToken(token, clientID, clientSecret, authMethod string) (bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	if token == "" {
		return false, nil
	}
	hash := sha256Hex(token)
	rec, exists := s.tokens[hash]
	if !exists {
		return false, nil
	}
	if clientID != "" {
		if !s.verifyClientAuthLocked(clientID, clientSecret, authMethod) || rec.ClientID != clientID {
			return false, nil
		}
	}
	s.revokeFamilyLocked(rec.FamilyID)
	if err := s.saveLocked(); err != nil {
		if tombErr := s.writeRevocationTombstoneLocked(); tombErr != nil {
			log.Printf("oauth_tombstone_write_failed op=revoke_token err=%v", tombErr)
		}
		log.Printf("oauth_revoke_token_persist_failed client_id=%s err=%v", rec.ClientID, err)
		return true, err
	}
	return true, nil
}
