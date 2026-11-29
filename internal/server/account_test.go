package server_test

import (
	"encoding/csv"
	"encoding/json"
	"io"
	"net/http"
	"strings"
	"testing"

	"github.com/kararnab/libraryZ/internal/auth"
	"github.com/kararnab/libraryZ/internal/server"
	"gorm.io/gorm"
)

// accountServer, when set, builds the account tests' server instead
// (account_postgres_test.go runs them on Postgres).
var accountServer func(t *testing.T) (server.Deps, *gorm.DB)

func newAccountServer(t *testing.T) (string, *outbox, *gorm.DB) {
	t.Helper()
	deps, db := newTestDeps(t)
	if accountServer != nil {
		deps, db = accountServer(t)
	}
	box := &outbox{}
	deps.Mail = auth.Mail{Outbox: box, PublicURL: recoveryPublicURL}
	return newServer(t, deps).URL, box, db
}

func send(t *testing.T, method, url, bearer string, body any) (int, string) {
	t.Helper()
	var r io.Reader
	if body != nil {
		r = mustJSON(t, body)
	}
	req, _ := http.NewRequest(method, url, r)
	req.Header.Set("Content-Type", "application/json")
	if bearer != "" {
		req.Header.Set("Authorization", bearer)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	out, _ := io.ReadAll(resp.Body)
	return resp.StatusCode, string(out)
}

type meBody struct {
	Email         string  `json:"email"`
	EmailVerified bool    `json:"email_verified"`
	PendingEmail  *string `json:"pending_email"`
}

func me(t *testing.T, base, bearer string) (int, meBody) {
	t.Helper()
	code, body := send(t, http.MethodGet, base+"/auth/me", bearer, nil)
	var m meBody
	if code == http.StatusOK {
		if err := json.Unmarshal([]byte(body), &m); err != nil {
			t.Fatal(err)
		}
	}
	return code, m
}

func count(t *testing.T, db *gorm.DB, table, where string, args ...any) int64 {
	t.Helper()
	var n int64
	if err := db.Table(table).Where(where, args...).Count(&n).Error; err != nil {
		t.Fatalf("count %s: %v", table, err)
	}
	return n
}

// An email change waits for the new address to confirm; then sign-in
// moves to it and the old address is told.
func TestEmailChangeEndToEnd(t *testing.T) {
	base, box, _ := newAccountServer(t)
	const old, next = "change-email-old@example.com", "change-email-new@example.com"
	bearer := signupLogin(t, base, old)
	signupLogin(t, base, "change-email-taken@example.com")

	change := func(pw, email string) (int, string) {
		return post(t, base+"/me/email", bearer, map[string]string{"current_password": pw, "new_email": email})
	}
	if code, _ := post(t, base+"/me/email", "", map[string]string{"current_password": testPassword, "new_email": next}); code != http.StatusUnauthorized {
		t.Fatalf("anonymous: %d", code)
	}
	if code, body := change("wrong-password", next); code != http.StatusForbidden || !strings.Contains(body, "incorrect") {
		t.Fatalf("wrong password: %d %q", code, body)
	}
	if code, _ := change("", next); code != http.StatusBadRequest {
		t.Fatalf("no password: %d", code)
	}
	if code, _ := change(testPassword, "not-an-email"); code != http.StatusBadRequest {
		t.Fatalf("invalid email: %d", code)
	}
	if code, body := change(testPassword, " Change-Email-Old@Example.com "); code != http.StatusBadRequest || !strings.Contains(body, "already your email") {
		t.Fatalf("same email: %d %q", code, body)
	}
	if code, _ := change(testPassword, "change-email-taken@example.com"); code != http.StatusConflict {
		t.Fatalf("taken email: %d", code)
	}
	if code, body := change(testPassword, next); code != http.StatusAccepted {
		t.Fatalf("change: %d %q", code, body)
	}
	if code, _ := change(testPassword, next); code != http.StatusTooManyRequests {
		t.Fatalf("again within the cooldown: %d", code)
	}
	if _, m := me(t, base, bearer); m.Email != old || m.PendingEmail == nil || *m.PendingEmail != next {
		t.Fatalf("pending: %+v", m)
	}
	// Nothing changes before the link is followed.
	if got := loginStatus(t, base, old, testPassword); got != http.StatusOK {
		t.Fatalf("old address before confirming: %d", got)
	}

	msgs := box.sent(auth.KindEmailChange, next)
	if len(msgs) != 1 {
		t.Fatalf("want 1 confirmation to the new address, got %d", len(msgs))
	}
	tok := tokenIn(t, msgs[0], "verify-email")
	code, body := post(t, base+"/auth/email-verification/complete", "", map[string]string{"token": tok})
	if code != http.StatusOK || !strings.Contains(body, next) {
		t.Fatalf("complete: %d %q", code, body)
	}
	if code, _ := post(t, base+"/auth/email-verification/complete", "", map[string]string{"token": tok}); code != http.StatusGone {
		t.Fatalf("reuse: %d", code)
	}

	if _, m := me(t, base, bearer); m.Email != next || !m.EmailVerified || m.PendingEmail != nil {
		t.Fatalf("after: %+v", m)
	}
	if got := loginStatus(t, base, old, testPassword); got != http.StatusUnauthorized {
		t.Fatalf("old address still signs in: %d", got)
	}
	if got := loginStatus(t, base, next, testPassword); got != http.StatusOK {
		t.Fatalf("new address refused: %d", got)
	}
	notices := box.sent(auth.KindEmailChanged, old)
	if len(notices) != 1 || !strings.Contains(notices[0].Text, next) || strings.Contains(notices[0].Text, "token=") {
		t.Fatalf("notice to the old address: %+v", notices)
	}
	// The old address is free again.
	signupLogin(t, base, old)
}

// A confirmation link whose address got an account meanwhile changes
// nothing.
func TestEmailChangeToAnAddressTakenMeanwhile(t *testing.T) {
	base, box, _ := newAccountServer(t)
	const old, next = "change-race-old@example.com", "change-race-new@example.com"
	bearer := signupLogin(t, base, old)
	if code, body := post(t, base+"/me/email", bearer, map[string]string{"current_password": testPassword, "new_email": next}); code != http.StatusAccepted {
		t.Fatalf("change: %d %q", code, body)
	}
	signupLogin(t, base, next)
	tok := tokenIn(t, box.sent(auth.KindEmailChange, next)[0], "verify-email")
	if code, _ := post(t, base+"/auth/email-verification/complete", "", map[string]string{"token": tok}); code != http.StatusConflict {
		t.Fatalf("complete: %d", code)
	}
	if _, m := me(t, base, bearer); m.Email != old {
		t.Fatalf("email changed anyway: %+v", m)
	}
}

// Deleting the account needs the password, removes what is personal, and
// leaves uploads and approved edits in the catalog with no one's name.
func TestDeleteAccount(t *testing.T) {
	base, _, db := newAccountServer(t)
	const email = "delete-me@example.com"
	bearer := signupLogin(t, base, email)
	pair := loginPair(t, base, email, testPassword)
	var uid uint
	db.Table("users").Select("id").Where("email = ?", email).Scan(&uid)

	mod := signupLogin(t, base, "delete-mod@example.com")
	grantModerator(t, db, "delete-mod@example.com")

	wid := createWork(t, base, bearer, "Kept Work", "Someone")
	if r := uploadEdition(t, base, bearer, wid, "txt", "en", []byte("a public domain text\n")); r.StatusCode != http.StatusCreated {
		t.Fatalf("upload: %d %s", r.StatusCode, readBody(r))
	}
	putLibrary(t, base, bearer, wid, map[string]any{"status": "reading", "notes": "mine"})
	var approved, pending struct {
		ID string `json:"id"`
	}
	_ = json.NewDecoder(submitContribution(t, base, bearer, wid, map[string]any{"title": "Better Title"}).Body).Decode(&approved)
	if r := postAuthed(t, base+"/contributions/"+approved.ID+"/approve", mod); r.StatusCode != http.StatusOK {
		t.Fatalf("approve: %d", r.StatusCode)
	}
	_ = json.NewDecoder(submitContribution(t, base, bearer, wid, map[string]any{"subtitle": "Pending"}).Body).Decode(&pending)

	if code, _ := send(t, http.MethodDelete, base+"/me", "", map[string]string{"password": testPassword}); code != http.StatusUnauthorized {
		t.Fatalf("anonymous: %d", code)
	}
	if code, _ := send(t, http.MethodDelete, base+"/me", bearer, map[string]string{"password": "wrong-password"}); code != http.StatusForbidden {
		t.Fatalf("wrong password: %d", code)
	}
	if code, _ := send(t, http.MethodDelete, base+"/me", bearer, map[string]string{}); code != http.StatusBadRequest {
		t.Fatalf("no password: %d", code)
	}
	if code, body := send(t, http.MethodDelete, base+"/me", bearer, map[string]string{"password": testPassword}); code != http.StatusNoContent {
		t.Fatalf("delete: %d %q", code, body)
	}

	// Signed out everywhere, at once.
	if code, _ := me(t, base, bearer); code != http.StatusUnauthorized {
		t.Fatalf("access token after delete: %d", code)
	}
	if code, _ := post(t, base+"/auth/refresh", "", map[string]string{"refresh_token": pair.RefreshToken}); code != http.StatusUnauthorized {
		t.Fatalf("refresh after delete: %d", code)
	}
	if got := loginStatus(t, base, email, testPassword); got != http.StatusUnauthorized {
		t.Fatalf("login after delete: %d", got)
	}

	sid := auth.SubjectID(uid)
	for table, where := range map[string][]any{
		"users":                {"id = ?", uid},
		"identities":           {"user_id = ?", uid},
		"user_roles":           {"user_id = ?", uid},
		"password_credentials": {"login = ?", email},
		"sessions":             {"subject_id = ?", sid},
		"one_time_tokens":      {"subject_id = ?", sid},
		"account_emails":       {"user_id = ?", uid},
		"user_books":           {"user_id = ?", uid},
		"contributions":        {"contributor_id = ?", uid},
		"editions":             {"uploaded_by_user_id = ?", uid},
		"works":                {"created_by_user_id = ?", uid},
	} {
		if n := count(t, db, table, where[0].(string), where[1:]...); n != 0 {
			t.Errorf("%s: %d rows still name the user", table, n)
		}
	}
	if n := count(t, db, "contributions", "id = ? AND contributor_id = 0", approved.ID); n != 1 {
		t.Error("the approved edit was not kept unattributed")
	}
	if n := count(t, db, "contributions", "id = ?", pending.ID); n != 0 {
		t.Error("the pending edit was kept")
	}
	if n := count(t, db, "editions", "work_id = ? AND uploaded_by_user_id = 0", wid); n != 1 {
		t.Error("the upload was not kept unattributed")
	}
	if r, _ := http.Get(base + "/works/" + wid); r.StatusCode != http.StatusOK {
		t.Errorf("the work is gone: %d", r.StatusCode)
	}

	// The address can sign up again, as a new account.
	again := signupLogin(t, base, email)
	if code, body := send(t, http.MethodGet, base+"/me/library", again, nil); code != http.StatusOK || strings.Contains(body, wid) {
		t.Fatalf("new account's library: %d %s", code, body)
	}
}

// The export carries the account's data; the CSV is safe to open in a
// spreadsheet.
func TestExport(t *testing.T) {
	base, _, _ := newAccountServer(t)
	const email = "export-me@example.com"
	bearer := signupLogin(t, base, email)
	wid := createWork(t, base, bearer, "=Formula Title", "Ann Author")
	if r := uploadEdition(t, base, bearer, wid, "txt", "en", []byte("another public domain text\n")); r.StatusCode != http.StatusCreated {
		t.Fatalf("upload: %d", r.StatusCode)
	}
	putLibrary(t, base, bearer, wid, map[string]any{"status": "read", "rating": 4, "notes": "Loved it, \"really\""})
	other := signupLogin(t, base, "export-other@example.com")
	putLibrary(t, base, other, createWork(t, base, other, "Not Mine", ""), map[string]any{"status": "want"})

	if code, _ := send(t, http.MethodGet, base+"/me/export", "", nil); code != http.StatusUnauthorized {
		t.Fatalf("anonymous: %d", code)
	}
	req, _ := http.NewRequest(http.MethodGet, base+"/me/export", nil)
	req.Header.Set("Authorization", bearer)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK || !strings.Contains(resp.Header.Get("Content-Disposition"), "attachment") {
		t.Fatalf("export: %d %v", resp.StatusCode, resp.Header)
	}
	raw, _ := io.ReadAll(resp.Body)
	var ex struct {
		Account struct {
			Email string `json:"email"`
		} `json:"account"`
		Library []struct {
			WorkID string `json:"work_id"`
			Title  string `json:"title"`
			Rating *int   `json:"rating"`
			Notes  string `json:"notes"`
		} `json:"library"`
		Uploads      []struct{ Format string } `json:"uploads"`
		WorksCreated []struct{ Title string }  `json:"works_created"`
		Sessions     []struct {
			CreatedAt string `json:"created_at"`
		} `json:"sessions"`
	}
	if err := json.Unmarshal(raw, &ex); err != nil {
		t.Fatalf("decode: %v\n%s", err, raw)
	}
	if ex.Account.Email != email || len(ex.Library) != 1 || ex.Library[0].Title != "=Formula Title" ||
		ex.Library[0].Rating == nil || *ex.Library[0].Rating != 4 || len(ex.Uploads) != 1 ||
		len(ex.WorksCreated) != 1 || len(ex.Sessions) == 0 {
		t.Fatalf("export:\n%s", raw)
	}
	for _, secret := range []string{"argon2", "token_hash", "TokenHash", "Not Mine"} {
		if strings.Contains(string(raw), secret) {
			t.Errorf("export contains %q", secret)
		}
	}

	code, body := send(t, http.MethodGet, base+"/me/export/library.csv", bearer, nil)
	if code != http.StatusOK {
		t.Fatalf("csv: %d", code)
	}
	rows, err := csv.NewReader(strings.NewReader(body)).ReadAll()
	if err != nil {
		t.Fatalf("csv parse: %v\n%s", err, body)
	}
	if len(rows) != 2 || rows[0][0] != "work_id" {
		t.Fatalf("csv rows:\n%s", body)
	}
	row := map[string]string{}
	for i, h := range rows[0] {
		row[h] = rows[1][i]
	}
	if row["title"] != "'=Formula Title" || row["rating"] != "4" || row["notes"] != `Loved it, "really"` || row["status"] != "read" {
		t.Fatalf("csv row: %v", row)
	}
}

func TestAccountRequestsOutOfBounds400(t *testing.T) {
	base, _, _ := newAccountServer(t)
	bearer := signupLogin(t, base, "limits-account@x.com")
	long := strings.Repeat("p", 1025)
	for name, c := range map[string]struct {
		method, path string
		body         map[string]string
	}{
		"change email: email":    {http.MethodPost, "/me/email", map[string]string{"current_password": testPassword, "new_email": strings.Repeat("e", 250) + "@x.com"}},
		"change email: password": {http.MethodPost, "/me/email", map[string]string{"current_password": long, "new_email": "fine@x.com"}},
		"delete: password":       {http.MethodDelete, "/me", map[string]string{"password": long}},
	} {
		if code, msg := send(t, c.method, base+c.path, bearer, c.body); code != http.StatusBadRequest {
			t.Errorf("%s: want 400, got %d %s", name, code, msg)
		}
	}
}
