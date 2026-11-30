package server_test

// Docs drift checks: every route New registers must be listed in README › API
// and in the OpenAPI spec, and every LIBRARYZ_* variable the server reads must
// be in README › Configuration. Both directions for routes, so a removed
// route doesn't linger in the docs either.

import (
	"go/ast"
	"go/parser"
	"go/token"
	"io/fs"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"sort"
	"strconv"
	"strings"
	"testing"
)

const repoRoot = "../.."

// pathParam normalizes {id}, {work_id}… so docs may name parameters freely.
var pathParam = regexp.MustCompile(`\{[^}]*\}`)

func routeKey(method, path string) string {
	return method + " " + pathParam.ReplaceAllString(path, "{}")
}

// registeredRoutes reads server.go's syntax tree for
// x.HandleFunc("/path", …).Methods(http.MethodX) and x.Handle(…).Methods(…).
func registeredRoutes(t *testing.T) []string {
	t.Helper()
	fset := token.NewFileSet()
	f, err := parser.ParseFile(fset, "server.go", nil, 0)
	if err != nil {
		t.Fatal(err)
	}
	var out []string
	ast.Inspect(f, func(n ast.Node) bool {
		call, ok := n.(*ast.CallExpr)
		if !ok {
			return true
		}
		sel, ok := call.Fun.(*ast.SelectorExpr)
		if !ok || sel.Sel.Name != "Methods" {
			return true
		}
		inner, ok := sel.X.(*ast.CallExpr)
		if !ok {
			return true
		}
		isel, ok := inner.Fun.(*ast.SelectorExpr)
		if !ok || (isel.Sel.Name != "HandleFunc" && isel.Sel.Name != "Handle") || len(inner.Args) == 0 {
			return true
		}
		lit, ok := inner.Args[0].(*ast.BasicLit)
		if !ok {
			t.Fatalf("%s: route path isn't a string literal", fset.Position(inner.Pos()))
		}
		path, _ := strconv.Unquote(lit.Value)
		for _, a := range call.Args {
			m, ok := a.(*ast.SelectorExpr)
			if !ok || !strings.HasPrefix(m.Sel.Name, "Method") {
				t.Fatalf("%s: method isn't http.MethodX", fset.Position(a.Pos()))
			}
			out = append(out, routeKey(strings.ToUpper(strings.TrimPrefix(m.Sel.Name, "Method")), path))
		}
		return true
	})
	if len(out) < 10 {
		t.Fatalf("found only %d routes in server.go; is the parser still matching?", len(out))
	}
	sort.Strings(out)
	return out
}

func readRepoFile(t *testing.T, name string) string {
	t.Helper()
	b, err := os.ReadFile(filepath.Join(repoRoot, name))
	if err != nil {
		t.Fatal(err)
	}
	return string(b)
}

// section is the text under a heading, up to the next heading of the same or
// a higher level (lines in fenced code blocks aren't headings).
func section(t *testing.T, doc, heading string) string {
	t.Helper()
	level := strings.Index(heading, " ") // "## API" -> 2
	var out []string
	in, fenced := false, false
	for _, line := range strings.Split(doc, "\n") {
		if strings.HasPrefix(line, "```") {
			fenced = !fenced
		}
		if !fenced && !strings.HasPrefix(line, "```") {
			if line == heading {
				in = true
				continue
			}
			if n := len(line) - len(strings.TrimLeft(line, "#")); in && n > 0 && n <= level && strings.HasPrefix(line[n:], " ") {
				break
			}
		}
		if in {
			out = append(out, line)
		}
	}
	if !in {
		t.Fatalf("README has no %q section", heading)
	}
	return strings.Join(out, "\n")
}

var readmeRoute = regexp.MustCompile(`(?m)^(GET|POST|PUT|DEL|DELETE|PATCH)\s+(/[^\s\[?]*)`)

func readmeRoutes(t *testing.T) []string {
	api := section(t, readRepoFile(t, "README.md"), "## API")
	var out []string
	for _, m := range readmeRoute.FindAllStringSubmatch(api, -1) {
		method := m[1]
		if method == "DEL" {
			method = "DELETE"
		}
		out = append(out, routeKey(method, m[2]))
	}
	return out
}

func specRoutes(t *testing.T) []string {
	var out []string
	path := ""
	inPaths := false
	for _, line := range strings.Split(readRepoFile(t, "openapi/libraryz.yaml"), "\n") {
		switch {
		case line == "paths:":
			inPaths = true
		case inPaths && line != "" && !strings.HasPrefix(line, " ") && !strings.HasPrefix(line, "#"):
			inPaths = false
		case inPaths && strings.HasPrefix(line, "  /") && strings.HasSuffix(line, ":"):
			path = strings.TrimSuffix(strings.TrimSpace(line), ":")
		case inPaths && path != "":
			for _, m := range []string{"get", "post", "put", "delete", "patch"} {
				if line == "    "+m+":" {
					out = append(out, routeKey(strings.ToUpper(m), path))
				}
			}
		}
	}
	return out
}

func TestRoutesDocumented(t *testing.T) {
	code := registeredRoutes(t)
	for _, doc := range []struct {
		name   string
		routes []string
	}{
		{"README.md › API", readmeRoutes(t)},
		{"openapi/libraryz.yaml", specRoutes(t)},
	} {
		for _, r := range code {
			if !slices.Contains(doc.routes, r) {
				t.Errorf("%s doesn't list %s", doc.name, r)
			}
		}
		for _, r := range doc.routes {
			if !slices.Contains(code, r) {
				t.Errorf("%s lists %s, which server.go doesn't register", doc.name, r)
			}
		}
	}
}

// internalEnv are variables the binary sets for itself, not configuration.
var internalEnv = map[string]bool{
	"LIBRARYZ_SANITIZE_CHILD":        true, // child-mode marker for the PDF sanitizer
	"LIBRARYZ_SANITIZE_CHILD_MEMORY": true,
}

var envName = regexp.MustCompile(`"(LIBRARYZ_[A-Z0-9_]*[A-Z0-9])"`)

func TestEnvVarsDocumented(t *testing.T) {
	read := map[string]string{} // name -> first file
	for _, dir := range []string{"cmd", "internal", "pkg"} {
		err := filepath.WalkDir(filepath.Join(repoRoot, dir), func(p string, d fs.DirEntry, err error) error {
			if err != nil || d.IsDir() || !strings.HasSuffix(p, ".go") || strings.HasSuffix(p, "_test.go") {
				return err
			}
			b, err := os.ReadFile(p)
			if err != nil {
				return err
			}
			for _, m := range envName.FindAllStringSubmatch(string(b), -1) {
				if _, seen := read[m[1]]; !seen {
					read[m[1]] = p
				}
			}
			return nil
		})
		if err != nil {
			t.Fatal(err)
		}
	}
	if len(read) < 10 {
		t.Fatalf("found only %d LIBRARYZ_* variables; is the scan still matching?", len(read))
	}
	cfg := section(t, readRepoFile(t, "README.md"), "## Configuration")
	for name, file := range read {
		if internalEnv[name] {
			continue
		}
		if !strings.Contains(cfg, "`"+name+"`") {
			t.Errorf("README.md › Configuration doesn't document %s (read in %s)", name, strings.TrimPrefix(file, repoRoot+"/"))
		}
	}
}
