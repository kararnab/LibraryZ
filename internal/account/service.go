// Package account is what a person can do with their whole account
// (PLAN.md 9.1): export everything LibraryZ keeps about them (#125) and
// delete the account (#124). It reads and writes other modules' tables by
// name, like contribution and library do, so it depends on no module but
// auth (for the password re-check).
package account

import (
	"context"
	"encoding/json"
	"errors"
	"time"

	"github.com/google/uuid"
	"github.com/kararnab/libraryZ/internal/auth"
	"github.com/kararnab/libraryZ/internal/middleware"
	"gorm.io/datatypes"
	"gorm.io/gorm"
)

// DeletedUser is the uploader / contributor id left on what a deleted
// account made that stays (uploaded editions, approved edits): no user has
// id 0. Nullable references (reviewer, creator, remover) become NULL.
const DeletedUser uint = 0

// ErrNotFound: the account is already gone.
var ErrNotFound = errors.New("account not found")

type Service struct{ db *gorm.DB }

func NewService(db *gorm.DB) *Service { return &Service{db: db} }

// Delete removes the account and everything personal attached to it, in
// one transaction: library, removals, recommendation state, pending and
// rejected edit suggestions, sessions, tokens, email records, roles,
// identities and the password. Uploaded editions and approved suggestions
// stay (the catalog depends on them), attributed to DeletedUser.
func (s *Service) Delete(ctx context.Context, uid uint) error {
	sid := middleware.SubjectID(uid)
	return s.db.WithContext(ctx).Transaction(func(tx *gorm.DB) error {
		if tx.Dialector.Name() == "postgres" {
			// Serializes with the email cap and email changes, which lock it too.
			if err := tx.Exec("SELECT 1 FROM users WHERE id = ? FOR UPDATE", uid).Error; err != nil {
				return err
			}
		}
		var u auth.User
		if res := tx.Select("id", "email").Where("id = ?", uid).Limit(1).Find(&u); res.Error != nil {
			return res.Error
		} else if res.RowsAffected == 0 {
			return ErrNotFound
		}
		steps := []struct {
			sql  string
			args []any
		}{
			// The reader's own data.
			{"DELETE FROM user_books WHERE user_id = ?", []any{uid}},
			{"DELETE FROM library_removals WHERE user_id = ?", []any{uid}},
			{"DELETE FROM rec_user_factors WHERE user_id = ?", []any{uid}},
			{"DELETE FROM rec_dismissals WHERE user_id = ?", []any{uid}},
			{"DELETE FROM contributions WHERE contributor_id = ? AND status <> 'approved'", []any{uid}},
			// What stays, unattributed. Raw tables: removed rows too.
			{"UPDATE contributions SET contributor_id = ? WHERE contributor_id = ?", []any{DeletedUser, uid}},
			{"UPDATE contributions SET reviewer_id = NULL WHERE reviewer_id = ?", []any{uid}},
			{"UPDATE editions SET uploaded_by_user_id = ? WHERE uploaded_by_user_id = ?", []any{DeletedUser, uid}},
			{"UPDATE editions SET deleted_by = NULL WHERE deleted_by = ?", []any{uid}},
			{"UPDATE works SET created_by_user_id = NULL WHERE created_by_user_id = ?", []any{uid}},
			{"UPDATE works SET deleted_by = NULL WHERE deleted_by = ?", []any{uid}},
			// Signing in.
			{"DELETE FROM session_rotations WHERE session_id IN (SELECT id FROM sessions WHERE subject_id = ?)", []any{sid}},
			{"DELETE FROM sessions WHERE subject_id = ?", []any{sid}},
			{"DELETE FROM one_time_tokens WHERE subject_id = ?", []any{sid}},
			{"DELETE FROM account_emails WHERE user_id = ?", []any{uid}},
			{"DELETE FROM password_credentials WHERE login IN (SELECT provider_id FROM identities WHERE user_id = ? AND provider = 'password')", []any{uid}},
			{"DELETE FROM password_credentials WHERE login = ?", []any{u.Email}},
			{"DELETE FROM identities WHERE user_id = ?", []any{uid}},
			{"DELETE FROM user_roles WHERE user_id = ?", []any{uid}},
			{"DELETE FROM users WHERE id = ?", []any{uid}},
		}
		for _, st := range steps {
			if err := tx.Exec(st.sql, st.args...).Error; err != nil {
				return err
			}
		}
		return nil
	})
}

// Export is everything LibraryZ keeps about one account, as GET /me/export
// returns it. Secrets (the password hash, token hashes) and derived
// numbers (recommendation factors) are left out.
type Export struct {
	ExportedAt    time.Time       `json:"exported_at"`
	Account       ExportAccount   `json:"account"`
	Library       []LibraryEntry  `json:"library"`
	Contributions []Contribution  `json:"contributions"`
	Uploads       []Upload        `json:"uploads"`
	WorksCreated  []WorkCreated   `json:"works_created"`
	Dismissed     []Dismissal     `json:"dismissed_recommendations"`
	Sessions      []ExportSession `json:"sessions"`
}

type ExportAccount struct {
	ID            uint       `json:"id"`
	Email         string     `json:"email"`
	Name          string     `json:"name"`
	CreatedAt     time.Time  `json:"created_at"`
	EmailVerified *time.Time `json:"email_verified_at"`
	PendingEmail  *string    `json:"pending_email,omitempty"`
	Roles         []string   `json:"roles"`
}

// LibraryEntry is a user_books row with the work it is about.
type LibraryEntry struct {
	WorkID          uuid.UUID  `json:"work_id"`
	Title           string     `json:"title"`
	Authors         string     `json:"authors"`
	ISBN            string     `json:"isbn,omitempty"`
	Status          string     `json:"status"`
	Shelf           string     `json:"shelf,omitempty"`
	CurrentPage     int        `json:"current_page"`
	TotalPages      int        `json:"total_pages"`
	ProgressPercent int        `json:"progress_percent"`
	Rating          *int       `json:"rating"`
	Notes           string     `json:"notes,omitempty"`
	NotesOther      string     `json:"notes_other,omitempty"`
	StartedAt       *time.Time `json:"started_at"`
	FinishedAt      *time.Time `json:"finished_at"`
	CreatedAt       time.Time  `json:"added_at"`
	UpdatedAt       time.Time  `json:"updated_at"`
}

type Contribution struct {
	ID        uuid.UUID      `json:"id"`
	WorkID    uuid.UUID      `json:"work_id"`
	Title     string         `json:"work_title"`
	Status    string         `json:"status"`
	Patch     datatypes.JSON `json:"patch"`
	CreatedAt time.Time      `json:"created_at"`
	DecidedAt *time.Time     `json:"decided_at"`
}

type Upload struct {
	ID        uuid.UUID  `json:"edition_id"`
	WorkID    uuid.UUID  `json:"work_id"`
	Title     string     `json:"work_title"`
	Format    string     `json:"format"`
	Language  string     `json:"language,omitempty"`
	SizeBytes int64      `json:"size_bytes"`
	SHA256    string     `json:"sha256"`
	CreatedAt time.Time  `json:"uploaded_at"`
	RemovedAt *time.Time `json:"removed_at"`
}

type WorkCreated struct {
	ID        uuid.UUID  `json:"work_id"`
	Title     string     `json:"title"`
	CreatedAt time.Time  `json:"created_at"`
	RemovedAt *time.Time `json:"removed_at"`
}

type Dismissal struct {
	WorkID    uuid.UUID `json:"work_id"`
	CreatedAt time.Time `json:"dismissed_at"`
}

type ExportSession struct {
	CreatedAt  time.Time `json:"created_at"`
	LastUsedAt time.Time `json:"last_used_at"`
	ExpiresAt  time.Time `json:"expires_at"`
	IP         string    `json:"ip,omitempty"`
	UserAgent  string    `json:"user_agent,omitempty"`
}

// Export gathers uid's data. Rows about removed works are included: the
// data is still the person's.
func (s *Service) Export(ctx context.Context, uid uint, now time.Time) (*Export, error) {
	db := s.db.WithContext(ctx)
	var u auth.User
	if res := db.Where("id = ?", uid).Limit(1).Find(&u); res.Error != nil {
		return nil, res.Error
	} else if res.RowsAffected == 0 {
		return nil, ErrNotFound
	}
	out := &Export{
		ExportedAt: now.UTC(),
		Account: ExportAccount{
			ID: u.ID, Email: u.Email, Name: u.Name, CreatedAt: u.CreatedAt,
			EmailVerified: u.EmailVerifiedAt, PendingEmail: u.PendingEmail, Roles: []string{},
		},
		Library: []LibraryEntry{}, Contributions: []Contribution{}, Uploads: []Upload{},
		WorksCreated: []WorkCreated{}, Dismissed: []Dismissal{}, Sessions: []ExportSession{},
	}
	if err := db.Table("user_roles").Where("user_id = ?", uid).Order("role").Pluck("role", &out.Account.Roles).Error; err != nil {
		return nil, err
	}
	var err error
	if out.Library, err = s.library(ctx, uid); err != nil {
		return nil, err
	}
	if err := db.Table("contributions c").
		Select("c.id, c.work_id, COALESCE(w.title, '') AS title, c.status, c.patch, c.created_at, c.decided_at").
		Joins("LEFT JOIN works w ON w.id = c.work_id").
		Where("c.contributor_id = ?", uid).Order("c.created_at").
		Scan(&out.Contributions).Error; err != nil {
		return nil, err
	}
	if err := db.Table("editions e").
		Select("e.id, e.work_id, COALESCE(w.title, '') AS title, e.format, e.language, e.size_bytes, e.sha256, e.created_at, e.deleted_at AS removed_at").
		Joins("LEFT JOIN works w ON w.id = e.work_id").
		Where("e.uploaded_by_user_id = ?", uid).Order("e.created_at").
		Scan(&out.Uploads).Error; err != nil {
		return nil, err
	}
	if err := db.Table("works").Select("id, title, created_at, deleted_at AS removed_at").
		Where("created_by_user_id = ?", uid).Order("created_at").
		Scan(&out.WorksCreated).Error; err != nil {
		return nil, err
	}
	if err := db.Table("rec_dismissals").Select("work_id, created_at").
		Where("user_id = ?", uid).Order("created_at").
		Scan(&out.Dismissed).Error; err != nil {
		return nil, err
	}
	var sessions []auth.Session
	if err := db.Where("subject_id = ? AND expires_at > ?", middleware.SubjectID(uid), now).
		Order("created_at").Find(&sessions).Error; err != nil {
		return nil, err
	}
	for _, se := range sessions {
		var attrs map[string]string
		_ = json.Unmarshal(se.Attrs, &attrs)
		out.Sessions = append(out.Sessions, ExportSession{
			CreatedAt: se.CreatedAt, LastUsedAt: se.LastUsedAt, ExpiresAt: se.ExpiresAt,
			IP: attrs["ip"], UserAgent: attrs["user_agent"],
		})
	}
	return out, nil
}

// library is uid's library with each work's title, oldest entry first.
func (s *Service) library(ctx context.Context, uid uint) ([]LibraryEntry, error) {
	out := []LibraryEntry{}
	err := s.db.WithContext(ctx).Table("user_books b").
		Select(`b.work_id, COALESCE(w.title, '') AS title, COALESCE(w.authors, '') AS authors,
			COALESCE(w.isbn, '') AS isbn, b.status, b.shelf, b.current_page, b.total_pages,
			b.progress_percent, b.rating, b.notes, b.notes_other, b.started_at, b.finished_at,
			b.created_at, b.updated_at`).
		Joins("LEFT JOIN works w ON w.id = b.work_id").
		Where("b.user_id = ?", uid).Order("b.created_at, b.work_id").
		Scan(&out).Error
	return out, err
}
