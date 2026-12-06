package seunggabi.indexignore;

import com.intellij.ide.util.PropertiesComponent;
import com.intellij.notification.Notification;
import com.intellij.notification.NotificationAction;
import com.intellij.notification.NotificationType;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.editor.EditorFactory;
import com.intellij.openapi.editor.event.DocumentEvent;
import com.intellij.openapi.editor.event.DocumentListener;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.fileTypes.FileTypeManager;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.module.ModuleManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.openapi.project.ProjectUtil;
import com.intellij.openapi.project.RootsChangeRescanningInfo;
import com.intellij.openapi.roots.ContentEntry;
import com.intellij.openapi.roots.ExcludeFolder;
import com.intellij.openapi.roots.ModuleRootManager;
import com.intellij.openapi.roots.ModuleRootModificationUtil;
import com.intellij.openapi.roots.ex.ProjectRootManagerEx;
import com.intellij.openapi.util.Computable;
import com.intellij.openapi.util.EmptyRunnable;
import com.intellij.openapi.util.registry.Registry;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VfsUtil;
import com.intellij.openapi.vfs.VfsUtilCore;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.vfs.VirtualFileManager;
import com.intellij.openapi.vfs.newvfs.BulkFileListener;
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent;
import com.intellij.openapi.vfs.newvfs.events.VFileEvent;
import com.intellij.util.Alarm;
import com.intellij.util.concurrency.AppExecutorUtil;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Per-project engine. Reads {@code .analysisignore} (unless the IDE's own support is on), the older
 * {@code .indexignore} and the personal rules kept in the IDE settings, finds the folders
 * they match and reports them to IntelliJ through {@link ExcludePolicy}: nothing is written to {@code .iml}, and
 * exclusions made by hand are never touched. The set is kept in {@link PropertiesComponent} so it applies from the
 * first moment the project opens.
 */
@Service(Service.Level.PROJECT)
public final class IndexIgnore implements Disposable {
  static final String FILE_NAME = ".indexignore";
  /** The platform's own file (IJPL-252267). New files are written here; the IDE reads it itself when {@link #BUILT_IN} is on. */
  static final String ANALYSIS_IGNORE = ".analysisignore";
  static final List<String> FILE_NAMES = List.of(ANALYSIS_IGNORE, FILE_NAME);
  static final String GROUP = "Index Ignore";
  /** Registry key of the built-in {@code .analysisignore} support (2026.3+, off by default, needs a restart). */
  static final String BUILT_IN = "ide.analysisignore.file.enabled";
  /** App-level: rules of this user for every project, never written into a project. */
  static final String PERSONAL = "indexignore.personal";
  /** 0.1.0 wrote exclusions into module roots; they are moved out once. */
  private static final String LEGACY_OURS = "indexignore.excluded";
  private static final String URLS = "indexignore.urls";
  private static final String OFFERED = "indexignore.offered";
  private static final Logger LOG = Logger.getInstance(IndexIgnore.class);
  private static final int MAX_DEPTH = 16;
  private static final int MAX_DIRS = 200_000;

  /** Never offered by default: build tools and SDKs rely on these being indexed (or handle them already). */
  static final Set<String> NEVER = Set.of("node_modules", "build", "out", "target", ".venv", "venv", ".git", ".idea",
      ".gradle", ".mvn", "src");
  /** Offered in the default file when such a folder exists. */
  static final List<String> SAFE = List.of(".omc", ".claude", ".cursor", "dist", "coverage", ".next", ".nuxt", ".turbo", ".cache",
      ".parcel-cache", ".pytest_cache", ".mypy_cache", ".ruff_cache", "__pycache__", "logs", "tmp");
  /** Folders of one person's AI tools: offered as personal rules, so teammates who don't use them get nothing. */
  static final Set<String> TOOLS = Set.of(".omc", ".claude", ".cursor");

  /** One line proposed for a new {@code .indexignore}, with the folders it would match. */
  record Candidate(String entry, List<String> matches, String source, boolean safe) {}

  private final Project project;
  private final Alarm alarm;
  /** File name → current text (editor document if open, else disk); missing = no such file. */
  private final Map<String, String> texts = new ConcurrentHashMap<>();
  private volatile String lastHandled;
  private volatile IgnoreRules rules = IgnoreRules.parse("");
  /** Folder URLs excluded right now; {@link ExcludePolicy} hands them to IntelliJ. */
  private volatile Set<String> excluded;
  private Notification pending;

  public IndexIgnore(Project project) {
    this.project = project;
    this.alarm = new Alarm(Alarm.ThreadToUse.POOLED_THREAD, this);
    List<String> saved = PropertiesComponent.getInstance(project).getList(URLS);
    this.excluded = saved == null ? Set.of() : Set.copyOf(saved);
  }

  static IndexIgnore get(Project p) {
    return p.getService(IndexIgnore.class);
  }

  @Override public void dispose() {}

  Set<String> excluded() {
    return excluded;
  }

  // ---- files -------------------------------------------------------------------------------------------------------

  Path base() {
    VirtualFile dir = ProjectUtil.guessProjectDir(project);
    return dir == null ? null : dir.toNioPath();
  }

  /** The file to open or create: {@code .analysisignore}, or {@code .indexignore} when only that one exists. */
  Path file() {
    Path b = base();
    if (b == null) return null;
    Path legacy = b.resolve(FILE_NAME), standard = b.resolve(ANALYSIS_IGNORE);
    return Files.isRegularFile(legacy) && !Files.isRegularFile(standard) ? legacy : standard;
  }

  /** Whether the IDE reads {@code .analysisignore} itself; then the plugin leaves that file to it. */
  static boolean builtIn() {
    return Registry.is(BUILT_IN, false);
  }

  static String personal() {
    return PropertiesComponent.getInstance().getValue(PERSONAL, "");
  }

  /** Saves the personal rules and applies them in every open project but {@code skip}. */
  static void setPersonal(String text, Project skip) {
    PropertiesComponent.getInstance().setValue(PERSONAL, text.strip(), "");
    for (Project p : ProjectManager.getInstance().getOpenProjects()) {
      if (!p.isDisposed() && p != skip) get(p).refresh();
    }
  }

  boolean anyFile() {
    Path b = base();
    return b != null && FILE_NAMES.stream().anyMatch(n -> Files.isRegularFile(b.resolve(n)));
  }

  String readText(Path p) {
    try {
      return p != null && Files.isRegularFile(p) ? Files.readString(p, StandardCharsets.UTF_8) : null;
    } catch (IOException e) {
      LOG.warn(e);
      return null;
    }
  }

  private void readAll() {
    Path b = base();
    if (b == null) return;
    for (String n : FILE_NAMES) {
      String t = readText(b.resolve(n));
      if (t == null) texts.remove(n);
      else texts.put(n, t);
    }
  }

  /**
   * One rule list: {@code .analysisignore} (skipped when the IDE handles it), {@code .indexignore}, then the personal
   * rules, so later lines can re-include with {@code !}.
   */
  private String combined() {
    StringBuilder b = new StringBuilder();
    for (String n : FILE_NAMES) {
      String t = texts.get(n);
      if (t != null && !(n.equals(ANALYSIS_IGNORE) && builtIn())) b.append(t).append('\n');
    }
    return b.append(personal()).append('\n').toString();
  }

  /** Re-reads everything and applies it (personal rules changed). */
  void refresh() {
    ApplicationManager.getApplication().executeOnPooledThread(() -> {
      lastHandled = null;
      readAll();
      update(true);
    });
  }

  // ---- startup and listening ---------------------------------------------------------------------------------------

  /**
   * When it applies, so nothing waits for a click: when the project opens, 1 s after the last edit of either file in
   * the editor (saved or not), when a file changes on disk (git checkout, another editor), and when a matching
   * folder is created.
   */
  void start() {
    project.getMessageBus().connect(this).subscribe(VirtualFileManager.VFS_CHANGES, new BulkFileListener() {
      @Override public void after(List<? extends VFileEvent> events) {
        onVfs(events);
      }
    });
    EditorFactory.getInstance().getEventMulticaster().addDocumentListener(new DocumentListener() {
      @Override public void documentChanged(DocumentEvent e) {
        VirtualFile vf = FileDocumentManager.getInstance().getFile(e.getDocument());
        Path b = base();
        if (vf == null || b == null || !vf.isInLocalFileSystem() || !FILE_NAMES.contains(vf.getName())
            || !vf.toNioPath().equals(b.resolve(vf.getName()))) return;
        texts.put(vf.getName(), e.getDocument().getText());
        schedule(() -> update(true));
      }
    }, this);
    migrateFromModuleRoots();
    readAll();
    if (!texts.isEmpty() || !personal().isEmpty() || !excluded.isEmpty()) update(false);
    if (texts.isEmpty() && !PropertiesComponent.getInstance(project).getBoolean(OFFERED)) {
      List<Candidate> candidates = candidates();
      if (candidates.stream().anyMatch(Candidate::safe)) {
        ApplicationManager.getApplication().invokeLater(() -> offerDefault(candidates), project.getDisposed());
      }
    }
  }

  private void schedule(Runnable r) {
    alarm.cancelAllRequests();
    alarm.addRequest(r, 1000);
  }

  private void onVfs(List<? extends VFileEvent> events) {
    Path b = base();
    if (b == null) return;
    String basePath = b.toString().replace('\\', '/');
    boolean fileChanged = false;
    List<String> newDirs = new ArrayList<>();
    for (VFileEvent e : events) {
      String p = e.getPath();
      if (FILE_NAMES.stream().anyMatch(n -> p.equals(basePath + "/" + n))) fileChanged = true;
      else if (e instanceof VFileCreateEvent c && c.isDirectory() && p.startsWith(basePath + "/")) newDirs.add(p);
    }
    if (fileChanged) schedule(() -> {
      readAll();
      update(true);
    });
    if (!newDirs.isEmpty() && !rules.isEmpty()) {
      ApplicationManager.getApplication().executeOnPooledThread(() -> newFolders(basePath, newDirs));
    }
  }

  /** Recomputes the excluded set from the current texts; tells IntelliJ when it changed. */
  private void update(boolean notify) {
    if (project.isDisposed()) return;
    String text = combined();
    if (Objects.equals(text, lastHandled)) return;
    lastHandled = text;
    IgnoreRules r = IgnoreRules.parse(text);
    rules = r;
    publish(compute(r), notify, false);
  }

  /** A folder created later (say, dist/ after a build) is excluded right away when the rules match it. */
  private void newFolders(String basePath, List<String> dirs) {
    IgnoreRules r = rules;
    Set<String> add = new LinkedHashSet<>();
    for (String d : dirs) {
      String rel = d.substring(basePath.length() + 1);
      if (r.isIgnored(rel, true) && !ancestorIgnored(r, rel)) add.add(VfsUtilCore.pathToUrl(d));
    }
    add.removeAll(excluded);
    if (add.isEmpty()) return;
    Set<String> next = new TreeSet<>(excluded);
    next.addAll(add);
    publish(next, false, false);
  }

  private static boolean ancestorIgnored(IgnoreRules r, String rel) {
    for (int i = rel.indexOf('/'); i > 0; i = rel.indexOf('/', i + 1)) {
      if (r.isIgnored(rel.substring(0, i), true)) return true;
    }
    return false;
  }

  /** Stores the set, rescans roots on the EDT and optionally says what changed. */
  private void publish(Set<String> next, boolean notify, boolean always) {
    Set<String> prev = excluded;
    if (next.equals(prev)) {
      if (always) ApplicationManager.getApplication().invokeLater(
          () -> info("Nothing to change", "The excluded folders match the file already."), project.getDisposed());
      return;
    }
    excluded = Set.copyOf(next);
    PropertiesComponent.getInstance(project).setList(URLS, new ArrayList<>(new TreeSet<>(next)));
    int added = (int) next.stream().filter(u -> !prev.contains(u)).count();
    int removed = (int) prev.stream().filter(u -> !next.contains(u)).count();
    ApplicationManager.getApplication().invokeLater(() -> {
      if (project.isDisposed()) return;
      Runnable rescan = () -> ProjectRootManagerEx.getInstanceEx(project)
          .makeRootsChange(EmptyRunnable.getInstance(), RootsChangeRescanningInfo.TOTAL_RESCAN);
      ApplicationManager.getApplication().runWriteAction(rescan);
      if (notify || always) {
        List<String> parts = new ArrayList<>();
        if (added > 0) parts.add("Excluded " + added + " folder" + (added == 1 ? "" : "s"));
        if (removed > 0) parts.add((parts.isEmpty() ? "I" : "i") + "ndexing " + removed + " again");
        info("Index Ignore applied", String.join(", ", parts) + ".");
      }
    }, project.getDisposed());
  }

  // ---- matching ----------------------------------------------------------------------------------------------------

  /** Folder URLs excluded by hand in module settings; the plugin leaves them and everything below alone. */
  Set<String> manualUrls() {
    return ApplicationManager.getApplication().runReadAction((Computable<Set<String>>) () -> {
      Set<String> out = new HashSet<>();
      if (project.isDisposed()) return out;
      for (Module m : ModuleManager.getInstance(project).getModules()) {
        for (ContentEntry ce : ModuleRootManager.getInstance(m).getContentEntries()) out.addAll(ce.getExcludeFolderUrls());
      }
      return out;
    });
  }

  /**
   * Folders the rules match now. A folder that is gone but still matched (dist/ after a clean) keeps its URL, so it is
   * excluded again the moment it comes back.
   */
  Set<String> compute(IgnoreRules r) {
    Path base = base();
    if (base == null || r.isEmpty()) return Set.of();
    Set<String> manual = manualUrls();
    boolean walkNodeModules = r.rules().stream().anyMatch(x -> x.pattern().contains("node_modules"));
    Set<String> want = new TreeSet<>();
    walk(base, (rel, url) -> {
      if (manual.contains(url)) return false;
      if (r.isIgnored(rel, true)) {
        want.add(url);
        return false;
      }
      return walkNodeModules || !rel.endsWith("node_modules") || rel.contains("node_modules/");
    });
    String baseUrl = VfsUtilCore.pathToUrl(base.toString().replace('\\', '/'));
    for (String url : excluded) {
      if (want.contains(url) || !url.startsWith(baseUrl + "/")) continue;
      String rel = url.substring(baseUrl.length() + 1);
      if (!Files.exists(base.resolve(rel)) && r.isIgnored(rel, true) && !ancestorIgnored(r, rel)) want.add(url);
    }
    return want;
  }

  /**
   * 0.1.0 stored exclusions in module roots (.iml); hand them back so only the policy decides. Done a few seconds after
   * opening, because IntelliJ reloads module roots from .iml early on and would undo it; repeated until it sticks.
   */
  private void migrateFromModuleRoots() {
    scheduleMigration(1);
  }

  private void scheduleMigration(int attempt) {
    List<String> legacy = PropertiesComponent.getInstance(project).getList(LEGACY_OURS);
    if (legacy == null || legacy.isEmpty() || attempt > 6) return;
    AppExecutorUtil.getAppScheduledExecutorService().schedule(() -> ApplicationManager.getApplication().invokeLater(() -> {
      if (project.isDisposed()) return;
      Set<String> remove = new HashSet<>(legacy);
      boolean left = false;
      for (Module m : ModuleManager.getInstance(project).getModules()) {
        boolean has = false;
        for (ContentEntry ce : ModuleRootManager.getInstance(m).getContentEntries()) {
          for (String u : ce.getExcludeFolderUrls()) has |= remove.contains(u);
        }
        if (!has) continue;
        left = true;
        ModuleRootModificationUtil.updateModel(m, model -> {
          for (ContentEntry ce : model.getContentEntries()) {
            for (ExcludeFolder ef : ce.getExcludeFolders()) {
              if (remove.contains(ef.getUrl())) ce.removeExcludeFolder(ef);
            }
          }
        });
      }
      if (left) {
        scheduleMigration(attempt + 1); // check again that the change stuck
        return;
      }
      PropertiesComponent.getInstance(project).setList(LEGACY_OURS, null);
      PropertiesComponent.getInstance(project).unsetValue(LEGACY_OURS);
      LOG.info("moved " + legacy.size() + " exclusions from module roots to the exclude policy");
      // those folders no longer count as hand-made: recompute
      ApplicationManager.getApplication().executeOnPooledThread(() -> {
        lastHandled = null;
        readAll();
        update(false);
      });
    }, project.getDisposed()), 5, TimeUnit.SECONDS);
  }

  /** Visits folders below base (not base itself); the visitor returns whether to go into the folder. */
  private interface DirVisitor {
    boolean visit(String rel, String url);
  }

  private static void walk(Path base, DirVisitor visitor) {
    FileTypeManager ftm = FileTypeManager.getInstance();
    int[] count = {0};
    try {
      Files.walkFileTree(base, Set.of(), MAX_DEPTH, new SimpleFileVisitor<>() {
        @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
          if (dir.equals(base)) return FileVisitResult.CONTINUE;
          if (++count[0] > MAX_DIRS) return FileVisitResult.TERMINATE;
          String name = dir.getFileName().toString();
          if (name.equals(".git") || name.equals(".idea") || ftm.isFileIgnored(name)
              || Files.isSymbolicLink(dir)) return FileVisitResult.SKIP_SUBTREE;
          String rel = base.relativize(dir).toString().replace('\\', '/');
          String url = VfsUtilCore.pathToUrl(dir.toString().replace('\\', '/'));
          return visitor.visit(rel, url) ? FileVisitResult.CONTINUE : FileVisitResult.SKIP_SUBTREE;
        }

        @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
          return FileVisitResult.CONTINUE;
        }

        @Override public FileVisitResult visitFileFailed(Path file, IOException exc) {
          return FileVisitResult.CONTINUE;
        }
      });
    } catch (IOException e) {
      LOG.warn(e);
    }
  }

  // ---- default file ------------------------------------------------------------------------------------------------

  /** Safe folder names that exist here, hand-made exclusions, and {@code .gitignore} lines that match folders. */
  List<Candidate> candidates() {
    Path base = base();
    if (base == null) return List.of();
    Map<String, List<String>> byName = new LinkedHashMap<>();
    Set<String> mine = personalLines();
    List<String> allDirs = new ArrayList<>();
    walk(base, (rel, url) -> {
      String name = rel.substring(rel.lastIndexOf('/') + 1);
      if (NEVER.contains(name)) return false;
      allDirs.add(rel);
      if (SAFE.contains(name) && !mine.contains(name + "/")) {
        byName.computeIfAbsent(name, k -> new ArrayList<>()).add(rel);
        return false;
      }
      return rel.chars().filter(ch -> ch == '/').count() < 5;
    });
    Map<String, Candidate> out = new LinkedHashMap<>();
    for (String name : SAFE) {
      List<String> found = byName.get(name);
      if (found == null) continue;
      if (TOOLS.contains(name)) { // personal rules apply in every project, so they match the name at any depth
        out.put(name + "/", new Candidate(name + "/", found, PERSONAL_SOURCE, true));
        continue;
      }
      // a name found only at the top is written root-relative, so a same-named folder deeper down stays indexed
      String entry = found.size() == 1 && found.get(0).equals(name) ? "/" + name + "/" : name + "/";
      out.put(entry, new Candidate(entry, found, "default", true));
    }
    // folders excluded by hand now: writing them down makes them part of the shared file (they stay hand-made)
    String baseUrl = VfsUtilCore.pathToUrl(base.toString().replace('\\', '/'));
    for (String url : new TreeSet<>(manualUrls())) {
      if (!url.startsWith(baseUrl + "/")) continue;
      String rel = url.substring(baseUrl.length() + 1);
      String entry = "/" + rel + "/";
      if (IgnoreRules.portable(entry) && !out.containsKey(entry) && Files.isDirectory(base.resolve(rel))) {
        out.put(entry, new Candidate(entry, List.of(rel), "excluded now", true));
      }
    }
    String gitignore = readText(base.resolve(".gitignore"));
    if (gitignore != null) {
      for (IgnoreRules.Rule rule : IgnoreRules.parse(gitignore).rules()) {
        if (rule.negated() || !IgnoreRules.portable(rule.line())) continue;
        String last = rule.pattern().substring(rule.pattern().lastIndexOf('/') + 1);
        if (NEVER.contains(last)) continue;
        IgnoreRules one = IgnoreRules.parse(rule.line());
        List<String> matches = new ArrayList<>();
        for (String d : allDirs) {
          if (one.isIgnored(d, true) && !ancestorIgnored(one, d)) matches.add(d);
        }
        if (matches.isEmpty() || matches.stream().anyMatch(m -> NEVER.contains(m.substring(m.lastIndexOf('/') + 1)))) continue;
        String entry = rule.line().trim();
        Candidate same = out.values().stream()
            .filter(c -> c.safe() && !c.source().equals(PERSONAL_SOURCE) && c.matches().equals(matches))
            .findFirst().orElse(null);
        if (same != null) {
          out.put(same.entry(), new Candidate(same.entry(), same.matches(), ".gitignore", true));
        } else if (!out.containsKey(entry)) {
          out.put(entry, new Candidate(entry, matches, ".gitignore", false));
        }
      }
    }
    return new ArrayList<>(out.values());
  }

  static final String PERSONAL_SOURCE = "personal (not committed)";

  private static Set<String> personalLines() {
    return Set.copyOf(List.of(personal().split("\\R")));
  }

  static String defaultText(Collection<String> entries) {
    StringBuilder b = new StringBuilder()
        .append("# Folders the IDE should not index or analyze, in .gitignore syntax.\n")
        .append("# Read by JetBrains IDEs 2026.3+ (registry ide.analysisignore.file.enabled, IJPL-252267)\n")
        .append("# and by the Index Ignore plugin. Keep node_modules, build/out/target and .venv indexed.\n\n");
    for (String e : entries) b.append(e).append('\n');
    return b.toString();
  }

  // ---- UI flows ----------------------------------------------------------------------------------------------------

  void offerDefault(List<Candidate> candidates) {
    PropertiesComponent.getInstance(project).setValue(OFFERED, true);
    long safe = candidates.stream().filter(Candidate::safe).count();
    Notification n = new Notification(GROUP, "Exclude tool folders from indexing?",
        "No " + ANALYSIS_IGNORE + " here yet. " + safe + " folder" + (safe == 1 ? "" : "s")
            + " (" + String.join(", ", candidates.stream().filter(Candidate::safe).map(Candidate::entry).limit(4).toList())
            + (safe > 4 ? ", …" : "") + ") could be left out of the index.",
        NotificationType.INFORMATION);
    n.addAction(NotificationAction.createSimpleExpiring("Review…", () -> createDefault(candidates)));
    n.addAction(NotificationAction.createSimpleExpiring("Not now", () -> {}));
    if (pending != null) pending.expire();
    pending = n;
    n.notify(project);
  }

  /**
   * Shows the candidates; checked tool folders go to the personal rules, the rest to a new {@code .analysisignore}
   * (when any), then applies.
   */
  void createDefault(List<Candidate> candidates) {
    List<PreviewDialog.Row> rows = new ArrayList<>();
    for (Candidate c : candidates) {
      String m = c.matches().size() == 1 ? c.matches().get(0)
          : c.matches().size() + " folders: " + String.join(", ", c.matches().stream().limit(3).toList())
              + (c.matches().size() > 3 ? ", …" : "");
      rows.add(new PreviewDialog.Row(c.safe(), c.entry(), m, c.source()));
    }
    PreviewDialog d = new PreviewDialog(project, "Create " + ANALYSIS_IGNORE,
        "Checked lines go into " + ANALYSIS_IGNORE + " (committed, for the team), personal ones into your IDE settings"
            + " (every project, never committed). The folders they match are excluded from indexing.",
        new String[]{"Line", "Matches", "Source"}, rows, "Create and Apply");
    if (!d.showAndGet()) return;
    List<String> team = new ArrayList<>(), mine = new ArrayList<>();
    for (PreviewDialog.Row r : d.checked()) (r.source().equals(PERSONAL_SOURCE) ? mine : team).add(r.first());
    if (!mine.isEmpty()) {
      Set<String> all = new LinkedHashSet<>(List.of(personal().split("\\R")));
      all.addAll(mine);
      all.remove("");
      setPersonal(String.join("\n", all), project);
    }
    if (!team.isEmpty()) writeFile(defaultText(team));
    applyNow();
  }

  void writeFile(String text) {
    Path f = file();
    if (f == null) return;
    String name = f.getFileName().toString();
    texts.put(name, text);
    VirtualFile dir = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(f.getParent());
    if (dir == null) return;
    WriteCommandAction.runWriteCommandAction(project, "Create " + name, null, () -> {
      try {
        VirtualFile vf = dir.findChild(name);
        if (vf == null) vf = dir.createChildData(this, name);
        VfsUtil.saveText(vf, text);
      } catch (IOException e) {
        LOG.warn(e);
      }
    });
  }

  /** Rescans the folders now and says what changed (Tools menu, new file). */
  void applyNow() {
    ApplicationManager.getApplication().executeOnPooledThread(() -> {
      readAll();
      String text = combined();
      lastHandled = text;
      IgnoreRules r = IgnoreRules.parse(text);
      rules = r;
      publish(compute(r), true, true);
    });
  }

  private void info(String title, String content) {
    new Notification(GROUP, title, content, NotificationType.INFORMATION).notify(project);
  }
}
