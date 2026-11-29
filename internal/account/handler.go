package account

import (
	"encoding/csv"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/kararnab/libraryZ/internal/auth"
	"github.com/kararnab/libraryZ/internal/middleware"
)

type Handler struct {
	svc  *Service
	auth *auth.Auth
	now  func() time.Time
}

func NewHandler(svc *Service, a *auth.Auth) *Handler {
	return &Handler{svc: svc, auth: a, now: time.Now}
}

// Delete (DELETE /me, authenticated) deletes the caller's account after
// re-checking the password. Every session ends with it; access tokens
// stop working at once (the user is loaded per request).
//
// 204 deleted · 400 no password · 403 wrong password · 429 throttled
// (sign-in's budget).
func (h *Handler) Delete(w http.ResponseWriter, r *http.Request) {
	uid, ok := middleware.UserID(r.Context())
	if !ok {
		http.Error(w, "unauthenticated", http.StatusUnauthorized)
		return
	}
	var req struct {
		Password string `json:"password"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}
	if !h.auth.RecheckPassword(w, r, uid, req.Password) {
		return
	}
	switch err := h.svc.Delete(r.Context(), uid); {
	case err == nil, errors.Is(err, ErrNotFound):
		// Logged without anything that names the person.
		log.Printf("account: user %d deleted their account", uid)
		w.WriteHeader(http.StatusNoContent)
	default:
		log.Printf("account: deleting user %d: %v", uid, err)
		http.Error(w, "internal error", http.StatusInternalServerError)
	}
}

// Export (GET /me/export, authenticated) answers the caller's data as a
// JSON download.
func (h *Handler) Export(w http.ResponseWriter, r *http.Request) {
	ex, ok := h.export(w, r)
	if !ok {
		return
	}
	attachment(w, "application/json", "libraryz-export-"+ex.ExportedAt.Format("2006-01-02")+".json")
	enc := json.NewEncoder(w)
	enc.SetIndent("", "  ")
	_ = enc.Encode(ex)
}

// ExportLibraryCSV (GET /me/export/library.csv, authenticated) answers the
// caller's library as CSV, for spreadsheets and other reading apps.
func (h *Handler) ExportLibraryCSV(w http.ResponseWriter, r *http.Request) {
	uid, ok := middleware.UserID(r.Context())
	if !ok {
		http.Error(w, "unauthenticated", http.StatusUnauthorized)
		return
	}
	entries, err := h.svc.library(r.Context(), uid)
	if err != nil {
		log.Printf("account: library export for user %d: %v", uid, err)
		http.Error(w, "internal error", http.StatusInternalServerError)
		return
	}
	attachment(w, "text/csv; charset=utf-8", "libraryz-library-"+h.now().UTC().Format("2006-01-02")+".csv")
	_ = WriteLibraryCSV(w, entries)
}

func (h *Handler) export(w http.ResponseWriter, r *http.Request) (*Export, bool) {
	uid, ok := middleware.UserID(r.Context())
	if !ok {
		http.Error(w, "unauthenticated", http.StatusUnauthorized)
		return nil, false
	}
	ex, err := h.svc.Export(r.Context(), uid, h.now())
	switch {
	case errors.Is(err, ErrNotFound):
		http.Error(w, "unauthenticated", http.StatusUnauthorized)
		return nil, false
	case err != nil:
		log.Printf("account: export for user %d: %v", uid, err)
		http.Error(w, "internal error", http.StatusInternalServerError)
		return nil, false
	}
	return ex, true
}

func attachment(w http.ResponseWriter, contentType, name string) {
	w.Header().Set("Content-Type", contentType)
	w.Header().Set("Content-Disposition", fmt.Sprintf("attachment; filename=%q", name))
	w.Header().Set("Cache-Control", "no-store")
}

// LibraryCSVHeader is the library CSV's first row.
var LibraryCSVHeader = []string{
	"work_id", "title", "authors", "isbn", "status", "shelf", "rating",
	"current_page", "total_pages", "progress_percent", "started_at", "finished_at",
	"added_at", "updated_at", "notes",
}

// WriteLibraryCSV writes entries as CSV (RFC 4180, a header row first).
func WriteLibraryCSV(w interface{ Write([]byte) (int, error) }, entries []LibraryEntry) error {
	cw := csv.NewWriter(w)
	if err := cw.Write(LibraryCSVHeader); err != nil {
		return err
	}
	day := func(t *time.Time) string {
		if t == nil {
			return ""
		}
		return t.UTC().Format(time.RFC3339)
	}
	for _, e := range entries {
		rating := ""
		if e.Rating != nil {
			rating = strconv.Itoa(*e.Rating)
		}
		added, updated := e.CreatedAt, e.UpdatedAt
		row := []string{
			e.WorkID.String(), e.Title, e.Authors, e.ISBN, e.Status, e.Shelf, rating,
			strconv.Itoa(e.CurrentPage), strconv.Itoa(e.TotalPages), strconv.Itoa(e.ProgressPercent),
			day(e.StartedAt), day(e.FinishedAt), day(&added), day(&updated), e.Notes,
		}
		for i := range row {
			row[i] = cellSafe(row[i])
		}
		if err := cw.Write(row); err != nil {
			return err
		}
	}
	cw.Flush()
	return cw.Error()
}

// cellSafe keeps a spreadsheet from running a cell as a formula: titles,
// shelves and notes are typed by people (and catalog fields by anyone),
// so one starting with = + - @ (or a tab / CR) gets a leading apostrophe,
// which spreadsheets hide.
func cellSafe(s string) string {
	if s != "" && strings.ContainsRune("=+-@\t\r", rune(s[0])) {
		return "'" + s
	}
	return s
}
