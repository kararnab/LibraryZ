//go:build postgres

// Run with DATABASE_URL set (see internal/auth/store_postgres_test.go).
// Drops and re-creates the public schema.
package server_test

import (
	"context"
	"os"
	"path/filepath"
	"testing"

	"github.com/kararnab/libraryZ/internal/migrations"
	"github.com/kararnab/libraryZ/internal/server"
	"github.com/kararnab/libraryZ/internal/storage"
	"gorm.io/driver/postgres"
	"gorm.io/gorm"
)

func postgresDeps(t *testing.T) (server.Deps, *gorm.DB) {
	t.Helper()
	dsn := os.Getenv("DATABASE_URL")
	if dsn == "" {
		t.Skip("DATABASE_URL not set; skipping postgres-tagged test")
	}
	db, err := gorm.Open(postgres.Open(dsn), &gorm.Config{})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if sqlDB, err := db.DB(); err == nil {
			sqlDB.Close()
		}
	})
	for _, s := range []string{`DROP SCHEMA public CASCADE`, `CREATE SCHEMA public`} {
		if err := db.Exec(s).Error; err != nil {
			t.Fatal(err)
		}
	}
	if err := migrations.Up(context.Background(), db); err != nil {
		t.Fatal(err)
	}
	store, err := storage.NewLocal(filepath.Join(t.TempDir(), "blobs"))
	if err != nil {
		t.Fatal(err)
	}
	return server.Deps{
		DB: db, Storage: store, MaxUploadBytes: 1 << 20, JWTSecret: testJWTSecret,
		LoadSubjectOnAccess: true,
	}, db
}

// The account tests again on Postgres: the deletion's raw SQL, the row
// locks and the email switch's updates differ by dialect.
func TestAccountFlowsPostgres(t *testing.T) {
	accountServer = postgresDeps
	t.Cleanup(func() { accountServer = nil })
	t.Run("email change", TestEmailChangeEndToEnd)
	t.Run("email taken meanwhile", TestEmailChangeToAnAddressTakenMeanwhile)
	t.Run("delete", TestDeleteAccount)
	t.Run("export", TestExport)
}
