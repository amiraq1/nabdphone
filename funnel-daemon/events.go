package main

import (
	"encoding/json"
	"io"
	"sync"
)

// event is one JSON line on stdout. Only these fields exist, so a secret cannot be added by accident.
// Detail is a redacted, bounded diagnostic string for the UI and log; secrets never enter it.
type event struct {
	Event   string `json:"event"`
	AuthURL string `json:"authUrl,omitempty"`
	FQDN    string `json:"fqdn,omitempty"`
	Mode    string `json:"mode,omitempty"`
	Code    string `json:"code,omitempty"`
	Detail  string `json:"detail,omitempty"`
}

// Error codes understood by the Android side (TunnelStateMachine).
const (
	codeBadConfig      = "bad_config"
	codeAuthFailed     = "auth_failed"
	codeNetwork        = "network"
	codeNetworkSetup   = "network_setup"
	codeListenFailed   = "listen_failed"
	codeFunnelDisabled = "funnel_disabled"
	codeHTTPSDisabled  = "https_disabled"
	codeInternal       = "internal"
)

type emitter struct {
	mu sync.Mutex
	w  io.Writer
}

func newEmitter(w io.Writer) *emitter { return &emitter{w: w} }

func (e *emitter) emit(ev event) {
	b, err := json.Marshal(ev)
	if err != nil {
		return
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	_, _ = e.w.Write(append(b, '\n'))
}

func (e *emitter) starting()               { e.emit(event{Event: "starting"}) }
func (e *emitter) stopped()                { e.emit(event{Event: "stopped"}) }
func (e *emitter) authRequired(url string) { e.emit(event{Event: "auth_required", AuthURL: url}) }
func (e *emitter) ready(fqdn, mode string) { e.emit(event{Event: "ready", FQDN: fqdn, Mode: mode}) }
func (e *emitter) failure(code, detail string) {
	e.emit(event{Event: "error", Code: code, Detail: detail})
}
