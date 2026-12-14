//go:build android

package main

import (
	"net/http"
	"os"
	"strings"
	"time"

	"tailscale.com/ipn/localapi"
	"tailscale.com/net/netmon"
)

func init() {
	// Tailscale excludes ipn/localapi/cert.go on GOOS=android, so tsnet cannot ask the
	// local backend for a Let's Encrypt certificate without this handler. Register it
	// through the public localapi API before the in-process handler is created.
	localapi.Register("cert/", serveAndroidCert)
}

func serveAndroidCert(h *localapi.Handler, w http.ResponseWriter, r *http.Request) {
	if h == nil || (!h.PermitWrite && !h.PermitCert) {
		http.Error(w, "cert access denied", http.StatusForbidden)
		return
	}
	domain, ok := strings.CutPrefix(r.URL.Path, "/localapi/v0/cert/")
	if !ok || domain == "" {
		http.Error(w, "invalid cert request", http.StatusBadRequest)
		return
	}
	var minValidity time.Duration
	if raw := r.URL.Query().Get("min_validity"); raw != "" {
		d, err := time.ParseDuration(raw)
		if err != nil {
			http.Error(w, "invalid min_validity", http.StatusBadRequest)
			return
		}
		minValidity = d
	}
	lb := h.LocalBackend()
	if lb == nil {
		http.Error(w, "backend unavailable", http.StatusServiceUnavailable)
		return
	}
	pair, err := lb.GetCertPEMWithValidity(r.Context(), domain, minValidity)
	if err != nil {
		http.Error(w, "certificate unavailable", http.StatusInternalServerError)
		return
	}
	w.Header().Set("Content-Type", "text/plain")
	switch r.URL.Query().Get("type") {
	case "", "crt", "cert":
		_, _ = w.Write(pair.CertPEM)
	case "key":
		_, _ = w.Write(pair.KeyPEM)
	case "pair":
		_, _ = w.Write(pair.KeyPEM)
		_, _ = w.Write(pair.CertPEM)
	default:
		http.Error(w, "invalid cert type", http.StatusBadRequest)
	}
}

func configurePlatform() {
	configureAndroidRoots()
	configureAndroidNetmon()
}

// Android 14+ serves system CA certificates from the Conscrypt APEX; point Go's
// system pool there as well as the legacy path when both exist.
func configureAndroidRoots() {
	if os.Getenv("SSL_CERT_DIR") != "" {
		return
	}
	var dirs []string
	for _, d := range []string{"/apex/com.android.conscrypt/cacerts", "/system/etc/security/cacerts"} {
		if fi, err := os.Stat(d); err == nil && fi.IsDir() {
			dirs = append(dirs, d)
		}
	}
	if len(dirs) > 0 {
		_ = os.Setenv("SSL_CERT_DIR", strings.Join(dirs, ":"))
	}
}

func configureAndroidNetmon() {
	list, defaultIface, parseErr := parseAndroidNetwork(os.Getenv("NABD_ANDROID_NETWORK"))
	netmon.RegisterInterfaceGetter(func() ([]netmon.Interface, error) {
		if parseErr != nil {
			return nil, parseErr
		}
		out := make([]netmon.Interface, len(list))
		copy(out, list)
		return out, nil
	})
	if parseErr == nil {
		netmon.UpdateLastKnownDefaultRouteInterface(defaultIface)
	}
}
