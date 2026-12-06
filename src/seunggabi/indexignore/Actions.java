package seunggabi.indexignore;

import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.fileEditor.OpenFileDescriptor;
import com.intellij.openapi.project.DumbAwareAction;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.util.registry.Registry;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.MissingResourceException;

/** Tools → Index Ignore actions. */
final class Actions {
  private Actions() {}

  /** Applies the file now (it also applies by itself on every edit). */
  public static final class Apply extends DumbAwareAction {
    @Override public void actionPerformed(AnActionEvent e) {
      Project p = e.getProject();
      if (p == null) return;
      IndexIgnore ii = IndexIgnore.get(p);
      if (!ii.anyFile() && IndexIgnore.personal().isEmpty()) {
        new Create().actionPerformed(e);
        return;
      }
      ii.applyNow();
    }

    @Override public void update(AnActionEvent e) {
      e.getPresentation().setEnabled(e.getProject() != null);
    }

    @Override public ActionUpdateThread getActionUpdateThread() {
      return ActionUpdateThread.BGT;
    }
  }

  /** Opens the file, or offers the default one when there is none. */
  public static final class Create extends DumbAwareAction {
    @Override public void actionPerformed(AnActionEvent e) {
      Project p = e.getProject();
      if (p == null) return;
      IndexIgnore ii = IndexIgnore.get(p);
      Path f = ii.file();
      if (f == null) return;
      if (Files.isRegularFile(f)) {
        VirtualFile vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(f);
        if (vf != null) new OpenFileDescriptor(p, vf).navigate(true);
        return;
      }
      ApplicationManager.getApplication().executeOnPooledThread(() -> {
        List<IndexIgnore.Candidate> candidates = ii.candidates();
        ApplicationManager.getApplication().invokeLater(() -> {
          if (candidates.isEmpty()) {
            ii.writeFile(IndexIgnore.defaultText(List.of()));
            VirtualFile vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(f);
            if (vf != null) new OpenFileDescriptor(p, vf).navigate(true);
          } else {
            ii.createDefault(candidates);
          }
        }, p.getDisposed());
      });
    }

    @Override public void update(AnActionEvent e) {
      e.getPresentation().setEnabled(e.getProject() != null);
    }

    @Override public ActionUpdateThread getActionUpdateThread() {
      return ActionUpdateThread.BGT;
    }
  }

  /** Rules of this user for every project, kept in the IDE settings and never committed. */
  public static final class Personal extends DumbAwareAction {
    @Override public void actionPerformed(AnActionEvent e) {
      String text = Messages.showMultilineInputDialog(e.getProject(),
          "Folders to leave out of indexing in every project, in .gitignore syntax. Kept in your IDE settings, "
              + "never written into a project: good for your own tool folders (.claude/, .cursor/, .omc/).",
          "Personal Index Ignore Rules", IndexIgnore.personal(), null, null);
      if (text != null) IndexIgnore.setPersonal(text, null);
    }

    @Override public ActionUpdateThread getActionUpdateThread() {
      return ActionUpdateThread.BGT;
    }
  }

  /** Turns on the IDE's own .analysisignore support (2026.3+), which is off by default. */
  public static final class UseBuiltIn extends DumbAwareAction {
    @Override public void actionPerformed(AnActionEvent e) {
      if (Messages.showYesNoDialog(e.getProject(),
          "The IDE will read .analysisignore itself (registry " + IndexIgnore.BUILT_IN + ") and Index Ignore will step"
              + " back for that file. .indexignore and your personal rules keep working. Restart the IDE now?",
          "Use Built-in .analysisignore Support", Messages.getQuestionIcon()) != Messages.YES) return;
      Registry.get(IndexIgnore.BUILT_IN).setValue(true);
      ApplicationManager.getApplication().restart();
    }

    @Override public void update(AnActionEvent e) {
      e.getPresentation().setEnabledAndVisible(available() && !IndexIgnore.builtIn());
    }

    /** The key exists from 2026.3 on. */
    private static boolean available() {
      try {
        Registry.get(IndexIgnore.BUILT_IN).asBoolean();
        return true;
      } catch (MissingResourceException ex) {
        return false;
      }
    }

    @Override public ActionUpdateThread getActionUpdateThread() {
      return ActionUpdateThread.BGT;
    }
  }
}
