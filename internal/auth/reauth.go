package auth

import (
	"context"
	"errors"
	"fmt"
	"log"
	"net/http"

	"github.com/kararnab/iam/v2"
	"github.com/kararnab/iam/v2/password"
	"github.com/kararnab/iam/v2/session"
)

// ErrWrongPassword is CheckPassword's answer to a password that isn't the
// account's.
var ErrWrongPassword = errors.New("auth: wrong password")

// CheckPassword re-checks a signed-in user's password before a sensitive
// change (email change, account deletion). It is a sign-in under the
// login throttles and keys, so these forms share sign-in's budget and can't
// guess faster than it; the session that sign-in starts is revoked at once.
// iam has no public "check a password" call, and ChangePassword's check
// can't be used without changing it.
//
// It returns nil, ErrWrongPassword, a *iam.RateLimitError, or another
// error (iam.ErrUnavailable when the stores are down).
func (a *Auth) CheckPassword(ctx context.Context, uid uint, pw string, client iam.ClientInfo) error {
	if pw == "" || len(pw) > PasswordPolicy.MaxLength {
		return ErrWrongPassword
	}
	var u User
	if found, err := takeOne(a.db.WithContext(ctx).Select("id", "email").Where("id = ?", uid), &u); err != nil {
		return err
	} else if !found {
		return ErrWrongPassword
	}
	res, err := a.Service.Login(ctx, iam.AuthRequest{
		Provider: password.ProviderName,
		Params:   map[string]string{"username": u.Email, "password": pw},
		Mode:     session.ModeBearer,
		Client:   client,
	})
	switch {
	case err == nil:
	case errors.Is(err, iam.ErrInvalidCredentials), errors.Is(err, iam.ErrUnknownIdentity),
		errors.Is(err, iam.ErrSubjectDisabled):
		return ErrWrongPassword
	default:
		return err
	}
	if revokeErr := a.Service.RevokeSession(ctx, res.Subject.ID, res.Session.ID); revokeErr != nil {
		// A stray session nobody holds the tokens of; it expires unused.
		log.Printf("auth: revoking the re-check session of user %d: %v", uid, revokeErr)
	}
	if res.Subject.ID != SubjectID(uid) {
		return fmt.Errorf("auth: login %q belongs to subject %s, not %d", u.Email, res.Subject.ID, uid)
	}
	return nil
}

// RecheckPassword runs CheckPassword for a request and, when it fails,
// writes the answer: 400 no password, 403 wrong (not 401: the caller is
// signed in, and a 401 would make the app refresh and retry), 429
// throttled, 503 unavailable. It reports whether the handler may go on.
func (a *Auth) RecheckPassword(w http.ResponseWriter, r *http.Request, uid uint, pw string) bool {
	if pw == "" {
		http.Error(w, "current password is required", http.StatusBadRequest)
		return false
	}
	if len(pw) > PasswordPolicy.MaxLength {
		http.Error(w, errMsgLongPassword, http.StatusBadRequest)
		return false
	}
	err := a.CheckPassword(r.Context(), uid, pw, a.HTTP.ClientInfo(r))
	var rl *iam.RateLimitError
	switch {
	case err == nil:
		return true
	case errors.Is(err, ErrWrongPassword):
		http.Error(w, msgWrongPassword, http.StatusForbidden)
	case errors.As(err, &rl):
		writeRateLimited(w, rl.RetryAfter)
	case errors.Is(err, iam.ErrUnavailable):
		http.Error(w, "temporarily unavailable", http.StatusServiceUnavailable)
	default:
		log.Printf("auth: password re-check for user %d failed: %v", uid, err)
		http.Error(w, "internal error", http.StatusInternalServerError)
	}
	return false
}
