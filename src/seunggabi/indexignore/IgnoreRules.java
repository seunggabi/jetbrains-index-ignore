package seunggabi.indexignore;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Gitignore-style rules read from a {@code .indexignore} file. Paths are relative to the folder holding the file,
 * use {@code /} and have no leading or trailing slash. The last matching rule wins, so {@code !} re-includes.
 * No IntelliJ classes here, so it is unit-tested on its own (see test/).
 */
public final class IgnoreRules {
  /** One non-comment line. */
  public record Rule(String line, int lineNumber, String pattern, boolean negated, boolean dirOnly, boolean anchored,
                     Pattern regex) {
    boolean matches(String path, boolean dir) {
      return (dir || !dirOnly) && regex.matcher(path).matches();
    }
  }

  private final List<Rule> rules;

  private IgnoreRules(List<Rule> rules) {
    this.rules = rules;
  }

  public List<Rule> rules() {
    return rules;
  }

  public boolean isEmpty() {
    return rules.isEmpty();
  }

  public static IgnoreRules parse(String text) {
    List<Rule> out = new ArrayList<>();
    String[] lines = text.split("\r?\n|\r", -1);
    for (int i = 0; i < lines.length; i++) {
      Rule r = parseLine(lines[i], i + 1);
      if (r != null) out.add(r);
    }
    return new IgnoreRules(List.copyOf(out));
  }

  /**
   * Whether the line means the same to the IDE's own {@code .analysisignore} reader (2026.3), which drops {@code !}
   * negation, {@code [..]} classes and backslash escapes. Only such lines are written to {@code .analysisignore}.
   */
  static boolean portable(String line) {
    String t = line.trim();
    return !t.startsWith("!") && t.indexOf('[') < 0 && t.indexOf('\\') < 0;
  }

  static Rule parseLine(String raw, int lineNumber) {
    String s = stripTrailingSpaces(raw);
    if (s.isEmpty() || s.startsWith("#")) return null;
    boolean negated = false;
    if (s.startsWith("!")) {
      negated = true;
      s = s.substring(1);
    } else if (s.startsWith("\\!") || s.startsWith("\\#")) {
      s = s.substring(1);
    }
    boolean dirOnly = false;
    while (s.endsWith("/") && !s.endsWith("\\/")) {
      dirOnly = true;
      s = s.substring(0, s.length() - 1);
    }
    // a slash at the start or in the middle anchors the pattern to the .indexignore folder
    boolean anchored = s.indexOf('/') >= 0;
    while (s.startsWith("/")) s = s.substring(1);
    if (s.isEmpty()) return null;
    String body = toRegex(s);
    String regex = anchored ? body : "(?:.*/)?" + body;
    return new Rule(raw, lineNumber, s, negated, dirOnly, anchored, Pattern.compile(regex));
  }

  /** Trailing spaces are dropped unless escaped with a backslash. */
  private static String stripTrailingSpaces(String s) {
    int end = s.length();
    while (end > 0 && (s.charAt(end - 1) == ' ' || s.charAt(end - 1) == '\t')) {
      if (end >= 2 && s.charAt(end - 2) == '\\') break;
      end--;
    }
    return s.substring(0, end);
  }

  static String toRegex(String glob) {
    StringBuilder b = new StringBuilder();
    int n = glob.length();
    for (int i = 0; i < n; i++) {
      char c = glob.charAt(i);
      if (c == '*') {
        boolean doubleStar = i + 1 < n && glob.charAt(i + 1) == '*';
        boolean atSegmentStart = i == 0 || glob.charAt(i - 1) == '/';
        if (doubleStar && atSegmentStart) {
          int after = i + 2;
          if (after == n) { // "**" at the end: everything below
            b.append(".*");
            i = after - 1;
            continue;
          }
          if (glob.charAt(after) == '/') { // "**/": zero or more folders
            b.append("(?:.*/)?");
            i = after;
            continue;
          }
        }
        b.append("[^/]*");
        while (i + 1 < n && glob.charAt(i + 1) == '*') i++;
      } else if (c == '?') {
        b.append("[^/]");
      } else if (c == '[') {
        int close = glob.indexOf(']', i + 2);
        if (close < 0) {
          b.append("\\[");
        } else {
          String set = glob.substring(i + 1, close);
          if (set.startsWith("!")) set = "^" + set.substring(1);
          b.append('[').append(set.replace("\\", "\\\\").replace("[", "\\[")).append(']');
          i = close;
        }
      } else if (c == '\\' && i + 1 < n) {
        b.append(Pattern.quote(String.valueOf(glob.charAt(++i))));
      } else {
        b.append(Pattern.quote(String.valueOf(c)));
      }
    }
    return b.toString();
  }

  /** Last matching rule for the path, or null. */
  public Rule match(String path, boolean dir) {
    Rule last = null;
    for (Rule r : rules) {
      if (r.matches(path, dir)) last = r;
    }
    return last;
  }

  public boolean isIgnored(String path, boolean dir) {
    Rule r = match(path, dir);
    return r != null && !r.negated();
  }
}
