package auth

import (
	"bytes"
	"context"
	"embed"
	"fmt"
	htmltemplate "html/template"
	"log/slog"
	"net/url"
	texttemplate "text/template"
	"time"

	"github.com/kararnab/onemailer"
	"gorm.io/gorm"
)

// Email kinds, as logged by onemailer (password_reset_sent, …) and stored
// in account_emails.
const (
	KindPasswordReset     = "password_reset"
	KindEmailVerification = "email_verification"
	// KindEmailChange confirms a new address (POST /me/email); it has its
	// own cap. KindEmailChanged tells the old address the change happened
	// (no link; one per completed change, so it isn't capped).
	KindEmailChange  = "email_change"
	KindEmailChanged = "email_changed"
)

// Per-account caps on recovery emails, per kind: no more than one every
// EmailCooldown and EmailDailyCap per 24 hours. They protect a person's
// inbox, which gateway limits can't (they see IPs, not accounts).
const (
	EmailCooldown = 2 * time.Minute
	EmailDailyCap = 5
	emailWindow   = 24 * time.Hour
)

//go:embed templates/*.tmpl
var templateFiles embed.FS

// emailTemplate is one kind's subject and parts.
type emailTemplate struct {
	subject string
	text    *texttemplate.Template
	html    *htmltemplate.Template
}

func parseEmail(subject, name string) emailTemplate {
	return emailTemplate{
		subject: subject,
		text:    texttemplate.Must(texttemplate.ParseFS(templateFiles, "templates/"+name+".txt.tmpl")),
		html:    htmltemplate.Must(htmltemplate.ParseFS(templateFiles, "templates/"+name+".html.tmpl")),
	}
}

var emailTemplates = map[string]emailTemplate{
	KindPasswordReset:     parseEmail("Reset your LibraryZ password", "password_reset"),
	KindEmailVerification: parseEmail("Confirm your email for LibraryZ", "verify_email"),
	KindEmailChange:       parseEmail("Confirm your new email for LibraryZ", "email_change"),
	KindEmailChanged:      parseEmail("Your LibraryZ email was changed", "email_changed"),
}

// linkPaths are the web app's pages for each kind's link. A changed
// address is confirmed on the same page as a verified one.
var linkPaths = map[string]string{
	KindPasswordReset:     "/reset-password",
	KindEmailVerification: "/verify-email",
	KindEmailChange:       "/verify-email",
}

// Outbox accepts messages for delivery off the request path:
// *onemailer.Queue in production, a recorder in tests.
type Outbox interface {
	Enqueue(m onemailer.Message) bool
}

// Mail configures the recovery emails.
type Mail struct {
	// Outbox delivers messages; nil means mail is off (nothing is sent,
	// and requests are answered as usual).
	Outbox Outbox
	// PublicURL is the web app's origin; links are
	// {PublicURL}/reset-password?token=… and /verify-email?token=….
	PublicURL string
	// CanReply adds "Questions? Reply to this email." (a Reply-To is set).
	CanReply bool
}

// emailData is what the templates see. Email is the recipient (for
// email_changed, the new address: OldEmail is the recipient). Link and Code
// carry the token: they go into the message only, never into a log.
type emailData struct {
	DisplayName, Email, OldEmail, Link, Code, Lifetime string
	CanReply                                           bool
}

func renderEmail(kind, to string, d emailData) (onemailer.Message, error) {
	t, ok := emailTemplates[kind]
	if !ok {
		return onemailer.Message{}, fmt.Errorf("auth: no email template for %q", kind)
	}
	var text, html bytes.Buffer
	if err := t.text.Execute(&text, d); err != nil {
		return onemailer.Message{}, err
	}
	if err := t.html.Execute(&html, d); err != nil {
		return onemailer.Message{}, err
	}
	return onemailer.Message{Kind: kind, To: to, Subject: t.subject, Text: text.String(), HTML: html.String()}, nil
}

// reserveEmail checks the account's cap for kind and, when there is room,
// records the send up front. It returns reason "cooldown" or "daily_cap"
// when capped, and a release func that forgets the record (call it when
// the message could not be queued). On Postgres the user's row is locked
// so concurrent requests are counted one after the other.
func (a *Auth) reserveEmail(ctx context.Context, userID uint, kind string) (reason string, release func(), err error) {
	now := a.now()
	var id uint
	err = a.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		if tx.Dialector.Name() == "postgres" {
			if err := tx.Exec("SELECT 1 FROM users WHERE id = ? FOR UPDATE", userID).Error; err != nil {
				return err
			}
		}
		count := func(since time.Time) (int64, error) {
			var n int64
			err := tx.Model(&AccountEmail{}).
				Where("user_id = ? AND kind = ? AND sent_at > ?", userID, kind, since).Count(&n).Error
			return n, err
		}
		recent, err := count(now.Add(-EmailCooldown))
		if err != nil {
			return err
		}
		today, err := count(now.Add(-emailWindow))
		if err != nil {
			return err
		}
		switch {
		case recent > 0:
			reason = "cooldown"
			return nil
		case today >= EmailDailyCap:
			reason = "daily_cap"
			return nil
		}
		row := AccountEmail{UserID: userID, Kind: kind, SentAt: now}
		if err := tx.Create(&row).Error; err != nil {
			return err
		}
		id = row.ID
		return nil
	})
	release = func() {
		if id != 0 {
			_ = a.db.Delete(&AccountEmail{}, id).Error
		}
	}
	return reason, release, err
}

// send renders and queues one recovery email to u's address. Nothing
// about the token is logged; a message that can't be queued gives its cap
// slot back.
func (h *Handler) send(kind string, u *User, token string, ttl time.Duration, release func()) {
	h.sendTo(kind, u, u.Email, emailData{Email: u.Email}, token, ttl, release)
}

// sendTo is send to an explicit address, with d's addresses filled in by
// the caller.
func (h *Handler) sendTo(kind string, u *User, to string, d emailData, token string, ttl time.Duration, release func()) {
	if path, ok := linkPaths[kind]; ok && h.mail.PublicURL != "" {
		d.Link = h.mail.PublicURL + path + "?token=" + url.QueryEscape(token)
	}
	d.DisplayName = u.Name
	if d.DisplayName == "" {
		d.DisplayName = "there"
	}
	d.Code, d.CanReply = token, h.mail.CanReply
	if ttl > 0 {
		d.Lifetime = onemailer.Lifetime(ttl)
	}
	m, err := renderEmail(kind, to, d)
	if err != nil {
		slog.Error("mail not rendered", "event", kind+"_not_sent", "reason", "template", "user_id", u.ID, "error", err.Error())
		release()
		return
	}
	m.Attrs = []slog.Attr{slog.Uint64("user_id", uint64(u.ID))}
	if h.mail.Outbox == nil {
		slog.Info("mail not sent", "event", kind+"_not_sent", "reason", "mail_off", "user_id", u.ID)
		release()
		return
	}
	if !h.mail.Outbox.Enqueue(m) {
		release() // onemailer logged why (queue_full / shutdown)
	}
}

// PurgeAccountEmails deletes send records older than the daily window.
func PurgeAccountEmails(ctx context.Context, db *gorm.DB, now time.Time) (int, error) {
	res := db.WithContext(ctx).Where("sent_at <= ?", now.Add(-emailWindow)).Delete(&AccountEmail{})
	return int(res.RowsAffected), res.Error
}
