package seunggabi.indexignore;

import com.intellij.codeInsight.completion.CompletionContributor;
import com.intellij.codeInsight.completion.CompletionParameters;
import com.intellij.codeInsight.completion.CompletionResultSet;
import com.intellij.codeInsight.lookup.LookupElementBuilder;
import com.intellij.icons.AllIcons;
import com.intellij.lang.annotation.AnnotationHolder;
import com.intellij.lang.annotation.Annotator;
import com.intellij.lang.annotation.HighlightSeverity;
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors;
import com.intellij.openapi.project.ProjectUtil;
import com.intellij.openapi.util.TextRange;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiPlainText;

/** Light editing help for {@code .indexignore} (a plain text file): highlighting, warnings and folder completion. */
final class Editor {
  private Editor() {}

  static boolean isIndexIgnore(PsiFile f) {
    return f != null && IndexIgnore.FILE_NAMES.contains(f.getName());
  }

  /** Comments, {@code !} and a warning on folders that build tools or SDKs need indexed. */
  public static final class Highlighter implements Annotator {
    @Override public void annotate(PsiElement element, AnnotationHolder holder) {
      if (!(element instanceof PsiPlainText) || !isIndexIgnore(element.getContainingFile())) return;
      String text = element.getText();
      boolean standard = IndexIgnore.ANALYSIS_IGNORE.equals(element.getContainingFile().getName());
      int start = 0;
      while (start <= text.length()) {
        int end = text.indexOf('\n', start);
        if (end < 0) end = text.length();
        line(text.substring(start, end), element.getTextRange().getStartOffset() + start, standard, holder);
        start = end + 1;
      }
    }

    private static void line(String line, int offset, boolean standard, AnnotationHolder holder) {
      String t = line.stripTrailing();
      if (t.isEmpty()) return;
      if (t.startsWith("#")) {
        holder.newSilentAnnotation(HighlightSeverity.INFORMATION).range(new TextRange(offset, offset + t.length()))
            .textAttributes(DefaultLanguageHighlighterColors.LINE_COMMENT).create();
        return;
      }
      if (standard && !IgnoreRules.portable(t)) {
        holder.newAnnotation(HighlightSeverity.WEAK_WARNING, "The IDE's own .analysisignore support skips '!', '[..]'"
                + " and '\\' lines; put this line in your personal rules (Tools | Index Ignore) or .indexignore")
            .range(new TextRange(offset, offset + t.length())).create();
      }
      if (t.startsWith("!")) {
        holder.newSilentAnnotation(HighlightSeverity.INFORMATION).range(new TextRange(offset, offset + 1))
            .textAttributes(DefaultLanguageHighlighterColors.KEYWORD).create();
      }
      String p = t.startsWith("!") ? t.substring(1) : t;
      while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
      String name = p.substring(p.lastIndexOf('/') + 1);
      if (!t.startsWith("!") && (name.equals("node_modules") || name.equals("build") || name.equals("out")
          || name.equals("target") || name.equals(".venv") || name.equals("venv"))) {
        holder.newAnnotation(HighlightSeverity.WEAK_WARNING, warning(name))
            .range(new TextRange(offset, offset + t.length())).create();
      }
    }

    private static String warning(String name) {
      return switch (name) {
        case "node_modules" -> "Excluding node_modules breaks JavaScript/TypeScript navigation and completion for packages";
        case ".venv", "venv" -> "The Python SDK usually lives here; excluding it can break imports and completion";
        default -> "Gradle/Maven already handle '" + name + "'; excluding it can hide generated sources";
      };
    }
  }

  /** Completes folder paths of the project (two levels deep) with a trailing slash. */
  public static final class Completion extends CompletionContributor {
    @Override public void fillCompletionVariants(CompletionParameters parameters, CompletionResultSet result) {
      PsiFile file = parameters.getOriginalFile();
      if (!isIndexIgnore(file)) return;
      VirtualFile base = ProjectUtil.guessProjectDir(file.getProject());
      if (base == null) return;
      String text = parameters.getEditor().getDocument().getText();
      int caret = parameters.getOffset();
      int lineStart = text.lastIndexOf('\n', caret - 1) + 1;
      String prefix = text.substring(lineStart, caret);
      if (prefix.startsWith("#")) return;
      String lead = prefix.startsWith("!") ? "!" : "";
      String path = prefix.substring(lead.length());
      boolean rooted = path.startsWith("/");
      CompletionResultSet r = result.withPrefixMatcher(path);
      for (VirtualFile child : base.getChildren()) {
        if (!child.isDirectory() || child.getName().equals(".git")) continue;
        String top = child.getName() + "/";
        r.addElement(LookupElementBuilder.create((rooted ? "/" : "") + top).withIcon(AllIcons.Nodes.Folder)
            .withTypeText("folder"));
        for (VirtualFile sub : child.getChildren()) {
          if (sub.isDirectory()) {
            r.addElement(LookupElementBuilder.create((rooted ? "/" : "") + top + sub.getName() + "/")
                .withIcon(AllIcons.Nodes.Folder).withTypeText("folder"));
          }
        }
      }
      r.stopHere();
    }
  }
}
