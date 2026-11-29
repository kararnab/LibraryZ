package auth

import (
	"context"
	"encoding/json"
	"errors"
	"log"
	"net/http"

	"github.com/kararnab/iam/v2"
	"github.com/kararnab/iam/v2/password"
	"github.com/kararnab/libraryZ/internal/middleware"
	"gorm.io/gorm"
)

// Changing the sign-in email (PLAN.md 9.1 #126). The new address is
// confirmed before anything changes: POST /me/email checks the password,
// remembers the address in users.pending_email and emails it an
// email-verification token (iam's, which carries the address). Following
// the link (POST /auth/email-verification/complete, the same endpoint as
// verifying the current address) switches the account over (users.email,
// the password identity and credential, all in one transaction), marks the
// new address verified, and tells the old address. Sessions stay signed in:
// the person who confirmed both knew the password and reads the new inbox.

var (
	errMsgSameEmail = "that is already your email"
	// errEmailTaken: the address got an account between request and link.
	errEmailTaken = errors.New("auth: email already registered")
)

// RequestEmailChange (POST /me/email, authenticated) emails a confirmation
// link to a new address.
//
// 202 sent · 400 bad body, invalid or unchanged address, no password ·
// 403 wrong password · 409 the address has an account · 429 throttled
// (the login throttles for the password, or the account's email cap).
func (h *Handler) RequestEmailChange(w http.ResponseWriter, r *http.Request) {
	uid, ok := middleware.UserID(r.Context())
	if !ok {
		http.Error(w, "unauthenticated", http.StatusUnauthorized)
		return
	}
	var req struct {
		CurrentPassword string `json:"current_password"`
		NewEmail        string `json:"new_email"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		http.Error(w, "invalid request body", http.StatusBadRequest)
		return
	}
	email := password.NormalizeLogin(req.NewEmail)
	if !validEmail(email) {
		http.Error(w, errMsgInvalidEmail, http.StatusBadRequest)
		return
	}
	var u User
	if err := h.auth.db.WithContext(r.Context()).Take(&u, uid).Error; err != nil {
		http.Error(w, "user not found", http.StatusNotFound)
		return
	}
	if email == u.Email {
		http.Error(w, errMsgSameEmail, http.StatusBadRequest)
		return
	}
	// The password first, so only the account holder learns whether the
	// address is registered (sign-up tells anyone, but needs no session).
	if !h.auth.RecheckPassword(w, r, uid, req.CurrentPassword) {
		return
	}
	var taken int64
	if err := h.auth.db.WithContext(r.Context()).Model(&User{}).Where("email = ?", email).Count(&taken).Error; err != nil {
		log.Printf("auth: email change for user %d: %v", uid, err)
		http.Error(w, "internal error", http.StatusInternalServerError)
		return
	}
	if taken > 0 {
		http.Error(w, errMsgEmailExists, http.StatusConflict)
		return
	}
	capped, release, err := h.auth.reserveEmail(r.Context(), uid, KindEmailChange)
	switch {
	case err != nil:
		log.Printf("auth: email change for user %d: %v", uid, err)
		http.Error(w, "internal error", http.StatusInternalServerError)
		return
	case capped == "cooldown":
		writeRateLimited(w, EmailCooldown)
		return
	case capped != "":
		writeRateLimited(w, emailWindow)
		return
	}
	// Issuing replaces the account's earlier verification token, so a link
	// for an earlier pending address stops working.
	issued, err := h.auth.Recovery.StartEmailVerification(r.Context(), iam.EmailVerificationRequest{
		SubjectID: middleware.SubjectID(uid),
		Email:     email,
		Client:    h.auth.HTTP.ClientInfo(r),
	})
	if err == nil {
		err = h.auth.db.WithContext(r.Context()).Model(&User{}).Where("id = ?", uid).
			Update("pending_email", email).Error
	}
	switch {
	case errors.Is(err, iam.ErrInvalidEmail):
		release()
		http.Error(w, errMsgInvalidEmail, http.StatusBadRequest)
		return
	case err != nil:
		release()
		log.Printf("auth: email change for user %d: %v", uid, err)
		http.Error(w, "internal error", http.StatusInternalServerError)
		return
	}
	h.sendTo(KindEmailChange, &u, email, emailData{Email: email}, issued.Token, VerificationTokenTTL, release)
	writeAccepted(w)
}

// applyEmailChange switches uid's account to email, which a verification
// link just proved, if it is still the pending address. It returns the old
// address, or "" when nothing was pending for it (the link is stale).
func (a *Auth) applyEmailChange(ctx context.Context, uid uint, email string) (*User, string, error) {
	var u User
	var old string
	err := a.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		if tx.Dialector.Name() == "postgres" {
			if err := tx.Exec("SELECT 1 FROM users WHERE id = ? FOR UPDATE", uid).Error; err != nil {
				return err
			}
		}
		if found, err := takeOne(tx.Where("id = ?", uid), &u); err != nil || !found {
			return err
		}
		if u.PendingEmail == nil || *u.PendingEmail != email {
			return nil
		}
		var taken int64
		if err := tx.Model(&User{}).Where("email = ? AND id <> ?", email, uid).Count(&taken).Error; err != nil {
			return err
		}
		if taken > 0 {
			return errEmailTaken
		}
		old = u.Email
		if err := tx.Model(&User{}).Where("id = ?", uid).Updates(map[string]any{
			"email": email, "email_verified_at": a.now(), "pending_email": nil,
		}).Error; err != nil {
			return err
		}
		// The password login is the address: move the identity and the
		// credential with it.
		if err := tx.Model(&Identity{}).
			Where("user_id = ? AND provider = ? AND provider_id = ?", uid, password.ProviderName, old).
			Update("provider_id", email).Error; err != nil {
			return err
		}
		return tx.Model(&PasswordCredential{}).Where("login = ?", old).Update("login", email).Error
	})
	if err != nil {
		return nil, "", err
	}
	u.Email = email
	return &u, old, nil
}
