package seunggabi.indexignore;

/** Plain-Java tests for the matcher: {@code ./build.sh} (runs on every build). Exits non-zero on the first failure. */
public final class IgnoreRulesTest {
  private static int passed;

  public static void main(String[] args) {
    // lines written to .analysisignore must mean the same to the IDE's own reader
    check(IgnoreRules.portable("dist/"), "plain folder portable");
    check(IgnoreRules.portable("/logs/"), "anchored folder portable");
    check(IgnoreRules.portable("**/__snapshots__/"), "double star portable");
    check(!IgnoreRules.portable("!keep/"), "negation not portable");
    check(!IgnoreRules.portable("log[0-9]/"), "class not portable");
    check(!IgnoreRules.portable("\\#notes/"), "escape not portable");

    // basics: name at any depth, dir-only, comments, blank lines
    IgnoreRules r = IgnoreRules.parse("# comment\n\ndist/\n.omc\n");
    yes(r, "dist", true);
    yes(r, "web/dist", true);
    no(r, "dist", false); // dist/ means folders only
    yes(r, ".omc", true);
    yes(r, "a/b/.omc", true);
    no(r, "distx", true);
    no(r, "# comment", true);
    check(r.rules().size() == 2, "comments and blank lines skipped");

    // leading slash anchors to the root
    r = IgnoreRules.parse("/logs/\n");
    yes(r, "logs", true);
    no(r, "app/logs", true);

    // a slash in the middle anchors too
    r = IgnoreRules.parse("docs/build\n");
    yes(r, "docs/build", true);
    no(r, "x/docs/build", true);

    // single star stays inside one segment
    r = IgnoreRules.parse("*.cache/\ntmp-*\n");
    yes(r, "a.cache", true);
    yes(r, "deep/b.cache", true);
    yes(r, "tmp-1", true);
    no(r, "tmp", true);
    r = IgnoreRules.parse("/packages/*/dist/\n");
    yes(r, "packages/a/dist", true);
    no(r, "packages/a/b/dist", true);

    // double star
    r = IgnoreRules.parse("**/generated/\n");
    yes(r, "generated", true);
    yes(r, "a/b/generated", true);
    r = IgnoreRules.parse("/out/**\n");
    yes(r, "out/x", true);
    yes(r, "out/x/y", true);
    no(r, "out", true);
    r = IgnoreRules.parse("/src/**/fixtures/\n");
    yes(r, "src/fixtures", true);
    yes(r, "src/a/b/fixtures", true);
    no(r, "lib/fixtures", true);

    // negation: last match wins
    r = IgnoreRules.parse("/data/*/\n!/data/keep/\n");
    yes(r, "data/raw", true);
    no(r, "data/keep", true);
    r = IgnoreRules.parse("!/data/keep/\n/data/*/\n");
    yes(r, "data/keep", true);
    check(r.rules().get(0).negated(), "negated flag");

    // question mark and character classes
    r = IgnoreRules.parse("log?/\ncache[0-9]/\nv[!0-9]/\n");
    yes(r, "logs", true);
    no(r, "log", true);
    yes(r, "cache7", true);
    no(r, "cachex", true);
    yes(r, "vx", true);
    no(r, "v1", true);

    // escapes, trailing spaces, dots are literal
    r = IgnoreRules.parse("\\#hash/\n\\!bang\nspaced   \n.next\n");
    yes(r, "#hash", true);
    yes(r, "!bang", true);
    yes(r, "spaced", true);
    yes(r, ".next", true);
    no(r, "xnext", true);

    // windows line endings
    r = IgnoreRules.parse("a/\r\nb/\r\n");
    yes(r, "a", true);
    yes(r, "b", true);

    // lone slash or empty pattern is ignored
    r = IgnoreRules.parse("/\n!\n");
    check(r.isEmpty(), "empty patterns dropped");

    System.out.println("IgnoreRulesTest: " + passed + " checks passed");
  }

  private static void yes(IgnoreRules r, String path, boolean dir) {
    check(r.isIgnored(path, dir), "expected ignored: " + path);
  }

  private static void no(IgnoreRules r, String path, boolean dir) {
    check(!r.isIgnored(path, dir), "expected not ignored: " + path);
  }

  private static void check(boolean ok, String what) {
    if (!ok) {
      System.err.println("FAIL: " + what);
      System.exit(1);
    }
    passed++;
  }
}
