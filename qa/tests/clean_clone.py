"""cleanCloneTest: a clean clone of the commit has what its build needs and names no local or private material.

The suite reads a temporary clone, never the working tree. In a checkout with git it clones HEAD, so files that are not
committed do not count. A copy of the tree without git (a measurement copies the files of the commit and builds them
before this suite runs) is committed first to a scratch repository with the rules of .gitignore, and that repository is
cloned. There, a file that .gitignore excludes must sit in a folder of build outputs: any other one could be a file of
the commit that such a clone would lose without a word. Nothing is built here: the build that runs this suite is the
build of a clean clone.
"""

import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest
import zipfile


ROOT = Path(__file__).resolve().parents[2]
TIMEOUT = 60
# The folders of .gitignore that the build and the installed packages fill, at the root or in a module.
OUTPUTS = {".gradle", ".kotlin", "build", "node_modules", "coverage", "dist", "runs"}
MODULES = {"app", "assignments", "beds", "web"}
# Fragments are joined so that this file does not hold what it looks for.
HOME_FOLDERS = ("ho" + "me", "Us" + "ers")
LOCAL_PATH = re.compile(r"(?<![\w.~-])/(?:" + "|".join(HOME_FOLDERS) + r")/[A-Za-z0-9._-]+"
                        r"|\b[A-Za-z]:\\{1,2}" + HOME_FOLDERS[1] + r"\\{1,2}[A-Za-z0-9._-]+")
PRIVATE_FOLDERS = ("pl" + "an", "insu" + "mos")
PRIVATE_FOLDER = re.compile(r"(?<![\w.-])(?:" + "|".join(PRIVATE_FOLDERS) + r")/")
# Names of the tooling that prepared the product, which a reader of the repository has no access to.
MACHINERY = re.compile("(?i)" + "|".join((
    r"ai[-_]" + "factory", "desafio-" + "urgencia", "wks-" + "personal", "carri" + "les/", "arran" + "que/",
    r"\bin" + r"cus\b", r"\bplan-0\d", "measure" + "_task", "close" + "_task", "verificar-" + "log")))
SECRET_NAMES = re.compile(r"(?:^|/)(?:\.env(?:\..*)?|\.npmrc|id_(?:rsa|ed25519|ecdsa)|.*\.(?:pem|key|p12|pfx|jks|keystore))$")
PINNED = re.compile(r"(?:[a-z0-9]+(?:[._-][a-z0-9]+)*/)*[a-z0-9]+(?:[._-][a-z0-9]+)*:[A-Za-z0-9_][A-Za-z0-9._-]*@sha256:[0-9a-f]{64}")
OWN_IMAGE = re.compile(r"urgency-[a-z]+:local")


def execute(*arguments):
    """A command with a fixed environment: no user or system configuration of git, no terminal, nothing printed."""
    environment = {"PATH": os.environ.get("PATH", "/usr/bin:/bin"), "HOME": tempfile.gettempdir(), "LC_ALL": "C",
                   "GIT_CONFIG_GLOBAL": os.devnull, "GIT_CONFIG_NOSYSTEM": "1", "GIT_TERMINAL_PROMPT": "0",
                   **{f"GIT_{role}_{field}": value for role in ("AUTHOR", "COMMITTER")
                      for field, value in (("NAME", "Clean clone"), ("EMAIL", "clean-clone@users.noreply.github.com"))}}
    return subprocess.run(arguments, env=environment, capture_output=True, text=True, timeout=TIMEOUT)


def run(*arguments):
    result = execute(*arguments)
    if result.returncode:
        raise AssertionError(f"{' '.join(arguments[:3])} failed: {result.stderr.strip()}")
    return result.stdout


def committed_checkout(root):
    """The commit of a checkout with git, or None when the tree is a copy without git."""
    if not (root / ".git").exists():
        return None
    if Path(run("git", "-C", str(root), "rev-parse", "--show-toplevel").strip()).resolve() != root.resolve():
        return None
    return run("git", "-C", str(root), "rev-parse", "HEAD").strip()


def is_output(name):
    first, *rest = name.rstrip("/").split("/")
    return first in OUTPUTS or first in MODULES and bool(rest) and rest[0] in OUTPUTS


def left_out(*repository):
    """Files that .gitignore keeps out of the repository and that are not in a folder of build outputs."""
    names = run("git", *repository, "ls-files", "-z", "--others", "--ignored", "--exclude-standard", "--directory").split("\0")
    return [name for name in names if name and not is_output(name)]


def clone(root, into):
    """Clone the commit of root into a new folder of into and return the folder and the commit."""
    commit = committed_checkout(root)
    source = root
    if commit is None:
        source = into / "source"
        run("git", "init", "-q", str(source))
        # From the root of the copy, because git lists files from the folder where it runs.
        repository = ("-C", str(root), "--git-dir", str(source / ".git"), "--work-tree", str(root))
        run("git", *repository, "add", "-A")
        lost = left_out(*repository)
        if lost:
            raise AssertionError(f"The copy has files that .gitignore excludes and that no build leaves: {', '.join(lost)}")
        run("git", "-C", str(source), "commit", "-q", "-m", "tree")
        commit = run("git", "-C", str(source), "rev-parse", "HEAD").strip()
    target = into / "clone"
    run("git", "clone", "-q", "--no-checkout", str(source), str(target))
    run("git", "-C", str(target), "checkout", "-q", "--detach", commit)
    return target, commit


def versioned(folder):
    return [name for name in run("git", "-C", str(folder), "ls-files", "-z").split("\0") if name]


def texts(folder, names):
    """The text of each file, by name. A file with a NUL byte in its first 8 KiB is binary and is left out."""
    found = {}
    for name in names:
        path = folder / name
        if path.is_symlink() or not path.is_file():
            continue
        data = path.read_bytes()
        if b"\0" not in data[:8192]:
            found[name] = data.decode("utf-8", errors="replace")
    return found


def lines_matching(pattern, documents):
    """Where the pattern appears, as file:line, without repeating what was found."""
    return [f"{name}:{number}" for name, text in sorted(documents.items())
            for number, line in enumerate(text.splitlines(), 1) if pattern.search(line)]


def private_paths(names):
    """Versioned paths that sit in a private folder."""
    return [name for name in names if any(part in PRIVATE_FOLDERS for part in name.split("/")[:-1])]


def missing_references(folder, documents):
    """Links and file names of the documents that the clone does not have and that the build does not generate."""
    names = set(versioned(folder))
    folders = {"/".join(name.split("/")[:index]) for name in names for index in range(1, name.count("/") + 1)}
    tops = {name.split("/")[0] for name in names}
    missing = []
    for document, text in sorted(documents.items()):
        candidates = []
        for target in re.findall(r"\]\(([^)\s]+)\)", text):
            if not re.match(r"[a-z][a-z0-9+.-]*:|#", target):
                candidates.append(os.path.normpath(os.path.join(os.path.dirname(document), target.split("#")[0])))
        for token in re.findall(r"`([^`\s]+)`", text):
            token = token.rstrip(".,;:")
            if (token.split("/")[0] in tops and "/" in token and re.search(r"\.[A-Za-z0-9]+$", token)
                    and not re.search(r"[*<>{}$|()=,]", token)):
                candidates.append(token)
        for path in candidates:
            if path in names or path in folders:
                continue
            # A file that .gitignore excludes is an output of the build, such as a coverage report.
            if execute("git", "-C", str(folder), "check-ignore", "-q", "--no-index", path).returncode:
                missing.append(f"{document}: {path}")
    return missing


class CleanCloneCase(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.scratch = Path(tempfile.mkdtemp(prefix="clean-clone-"))
        cls.clone, cls.commit = clone(ROOT, cls.scratch)
        cls.names = versioned(cls.clone)
        cls.texts = texts(cls.clone, cls.names)

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls.scratch, ignore_errors=True)

    def git(self, *arguments):
        return run("git", "-C", str(self.clone), *arguments)


class CloneTest(CleanCloneCase):
    def test_the_clone_holds_the_commit_and_nothing_else(self):
        self.assertEqual(self.git("rev-parse", "HEAD").strip(), self.commit)
        self.assertGreater(len(self.names), 0, "The commit has no files")
        self.assertEqual(self.git("status", "--porcelain=v1", "--untracked-files=all", "--ignored"), "",
                         "A fresh clone already differs from its commit (filters, line endings or generated files)")
        self.assertEqual(self.git("ls-files", "-ci", "--exclude-standard"), "", "A versioned file is one that .gitignore excludes")
        entries = [line.split(None, 3) for line in self.git("ls-files", "-s").splitlines()]
        self.assertEqual([path for mode, _, _, path in entries if mode == "160000"], [],
                         "A submodule needs a repository that the clone does not bring")
        for mode, _, _, path in entries:
            if mode == "120000":
                target = os.readlink(self.clone / path)
                inside = os.path.normpath(os.path.join(os.path.dirname(path), target))
                self.assertFalse(os.path.isabs(target) or inside.startswith(".."), f"{path} links outside the clone")
        self.assertEqual([name for name in self.names if SECRET_NAMES.search(name)], [],
                         "A key, an environment file or a registry configuration is versioned")


class ContentTest(CleanCloneCase):
    def test_no_versioned_file_names_a_local_path(self):
        self.assertEqual(lines_matching(LOCAL_PATH, self.texts), [], "These lines name a folder of a computer")

    def test_no_versioned_file_points_to_a_private_folder(self):
        self.assertEqual(private_paths(self.names), [], "These files sit in a private folder")
        self.assertEqual(lines_matching(PRIVATE_FOLDER, self.texts), [], "These lines point to a private folder")

    def test_no_versioned_file_names_the_tooling_that_prepared_it(self):
        self.assertEqual(lines_matching(MACHINERY, self.texts), [], "These lines name tooling outside the repository")

    def test_the_documents_point_only_to_files_of_the_clone(self):
        documents = {name: text for name, text in self.texts.items()
                     if name.endswith(".md") and (name == "README.md" or name.startswith("docs/"))}
        self.assertIn("README.md", documents)
        self.assertEqual(missing_references(self.clone, documents), [],
                         "These documents name files that the clone does not have and the build does not generate")


class BuildInputTest(CleanCloneCase):
    def test_the_gradle_wrapper_comes_with_the_clone_and_pins_its_distribution(self):
        modes = {path: mode for mode, _, _, path in (line.split(None, 3) for line in self.git("ls-files", "-s").splitlines())}
        self.assertEqual(modes.get("gradlew"), "100755", "gradlew must be versioned as an executable")
        self.assertTrue(os.access(self.clone / "gradlew", os.X_OK))
        self.assertIn("gradlew.bat", modes)
        with zipfile.ZipFile(self.clone / "gradle/wrapper/gradle-wrapper.jar") as jar:
            self.assertIn("org/gradle/wrapper/GradleWrapperMain.class", jar.namelist())
        properties = dict(line.split("=", 1) for line in self.texts["gradle/wrapper/gradle-wrapper.properties"].splitlines()
                          if "=" in line and not line.startswith("#"))
        version = re.fullmatch(r"https\\://services\.gradle\.org/distributions/gradle-(\d+\.\d+(?:\.\d+)?)-bin\.zip",
                               properties.get("distributionUrl", ""))
        self.assertIsNotNone(version, "The wrapper must download a released distribution of Gradle")
        self.assertRegex(properties.get("distributionSha256Sum", ""), r"^[0-9a-f]{64}$", "The distribution needs its checksum")
        self.assertEqual(properties.get("validateDistributionUrl"), "true")
        self.assertIn(f"Gradle {version[1]}", self.texts["README.md"], "The README names another version of Gradle")

    def test_the_backend_resolves_its_dependencies_from_lockfiles(self):
        settings = self.texts["settings.gradle.kts"]
        modules = re.findall(r'"([a-z][a-z0-9-]*)"', " ".join(re.findall(r"\binclude\(([^)]*)\)", settings)))
        self.assertEqual(sorted(modules), ["app", "assignments", "beds"])
        self.assertRegex(self.texts["build.gradle.kts"], r"dependencyLocking\s*\{\s*lockAllConfigurations\(\)\s*\}")
        for module in modules:
            with self.subTest(module=module):
                lockfile = self.texts.get(f"{module}/gradle.lockfile", "")
                self.assertTrue(lockfile.startswith("# This is a Gradle generated file for dependency locking."),
                                f"{module} has no lockfile")
                self.assertRegex(lockfile, r"(?m)^[\w.-]+:[\w.-]+:[\w.+-]+=\w")
        scripts = {name: text for name, text in self.texts.items()
                   if name.endswith(".gradle.kts") or name in ("gradle.properties", "settings.gradle.kts")}
        self.assertEqual(lines_matching(re.compile(r"\bmavenLocal\(\)|\bflatDir\b|\bincludeBuild\(|\"\.\./|"
                                                   r"^\s*org\.gradle\.java\.home\s*="), scripts), [],
                         "The build reads something that only one computer has")

    def test_the_frontend_installs_exactly_its_lockfile(self):
        manifest = json.loads(self.texts["web/package.json"])
        lock = json.loads(self.texts["web/package-lock.json"])
        self.assertEqual(lock.get("lockfileVersion"), 3)
        root = lock["packages"][""]
        for key in ("name", "version"):
            self.assertEqual(root.get(key), manifest.get(key))
        for key in ("dependencies", "devDependencies"):
            self.assertEqual(root.get(key, {}), manifest.get(key, {}), f"package-lock.json is behind package.json ({key})")
        packages = {name: entry for name, entry in lock["packages"].items() if name}
        self.assertGreater(len(packages), 0)
        loose = [name for name, entry in packages.items()
                 if entry.get("link") or not str(entry.get("resolved", "")).startswith("https://registry.npmjs.org/")
                 or not str(entry.get("integrity", "")).startswith("sha512-")]
        self.assertEqual(loose, [], "These packages are not fixed to the public registry by their checksum")
        self.assertRegex(self.texts["build.gradle.kts"], r'commandLine\("npm", "ci"', "The build must install with npm ci")

    def test_compose_and_the_dockerfiles_use_only_pinned_or_own_images(self):
        composes = [name for name in self.names if re.search(r"(?:^|/)compose[^/]*\.ya?ml$", name)]
        dockerfiles = [name for name in self.names if re.search(r"(?:^|/)Dockerfile$", name)]
        self.assertIn("compose.yaml", composes)
        self.assertGreaterEqual(len(dockerfiles), 4)
        loose = []
        for name in composes:
            for image in re.findall(r"(?m)^\s+image:\s*[\"']?([^\s\"'#]+)", self.texts[name]):
                if not (PINNED.fullmatch(image) or OWN_IMAGE.fullmatch(image)):
                    loose.append(f"{name}: {image}")
        for name in dockerfiles:
            stages = set()
            for image, alias in re.findall(r"(?im)^\s*FROM\s+(?:--\S+\s+)*(\S+)(?:\s+AS\s+(\S+))?", self.texts[name]):
                if not (PINNED.fullmatch(image) or image == "scratch" or image in stages):
                    loose.append(f"{name}: {image}")
                stages.add(alias)
        self.assertEqual(loose, [], "These images are not pinned by digest and are not built here")


class ControlTest(unittest.TestCase):
    """The checks above find what they look for: a synthetic repository with one planted line of each kind."""

    def test_a_planted_local_path_private_folder_and_tool_name_are_found(self):
        planted = {"docs/a.md": "see /" + HOME_FOLDERS[0] + "/someone/notes\n",
                   "docs/b.md": "a file of " + PRIVATE_FOLDERS[0] + "/postman\n",
                   "scripts/c.sh": "# run with " + "ai-" + "factory\n",
                   "web/d.json": '{"path": "C:\\\\' + HOME_FOLDERS[1] + '\\\\someone"}\n',
                   PRIVATE_FOLDERS[1] + "/e.txt": "clean\n",
                   "docs/f.md": "[guide](missing.md) and `docs/absent.md`\n",
                   "README.md": "clean, ${HOME}/.config and infra/" + PRIVATE_FOLDERS[0] + ".json\n"}
        with tempfile.TemporaryDirectory(prefix="clean-clone-control-") as folder:
            source = Path(folder) / "source"
            for name, text in planted.items():
                (source / name).parent.mkdir(parents=True, exist_ok=True)
                (source / name).write_text(text)
            run("git", "init", "-q", str(source))
            run("git", "-C", str(source), "add", "-A")
            run("git", "-C", str(source), "commit", "-q", "-m", "control")
            target, _ = clone(source, Path(folder))
            names = versioned(target)
            documents = texts(target, names)
            self.assertEqual(lines_matching(LOCAL_PATH, documents), ["docs/a.md:1", "web/d.json:1"])
            self.assertEqual(lines_matching(PRIVATE_FOLDER, documents), ["docs/b.md:1"])
            self.assertEqual(private_paths(names), [PRIVATE_FOLDERS[1] + "/e.txt"])
            self.assertEqual(lines_matching(MACHINERY, documents), ["scripts/c.sh:1"])
            found = missing_references(target, {name: documents[name] for name in ("docs/f.md", "README.md")})
            self.assertEqual(found, ["docs/f.md: docs/missing.md", "docs/f.md: docs/absent.md"])
            self.assertNotIn("someone", " ".join(lines_matching(LOCAL_PATH, documents)), "A finding repeats the path")
            # A copy without git keeps what .gitignore excludes out of the clone, as the outputs of a build.
            export = Path(folder) / "export"
            shutil.copytree(source, export, ignore=shutil.ignore_patterns(".git"))
            (export / ".gitignore").write_text("build/\n")
            (export / "build").mkdir()
            (export / "build/out.md").write_text("/" + HOME_FOLDERS[0] + "/someone/out\n")
            (Path(folder) / "second").mkdir()
            exported, _ = clone(export, Path(folder) / "second")
            self.assertEqual(sorted(versioned(exported)), sorted([*names, ".gitignore"]))
            # An excluded file in any other place may be one of the commit, so the copy is refused.
            (export / ".gitignore").write_text("build/\nruns/\n*.log\n")
            for index, name in enumerate(("docs/kept.log", "docs/runs/kept.txt")):
                (export / name).parent.mkdir(exist_ok=True)
                (export / name).write_text("versioned by force\n")
                (Path(folder) / f"refused-{index}").mkdir()
                with self.assertRaisesRegex(AssertionError, f"no build leaves: {os.path.dirname(name)}/"):
                    clone(export, Path(folder) / f"refused-{index}")
                (export / name).unlink()

    def test_a_clone_that_cannot_be_built_the_same_way_is_refused(self):
        def replaced(name, old, new):
            def change(folder):
                text = (folder / name).read_text(encoding="utf-8")
                self.assertIn(old, text, f"The change of {name} must apply")
                (folder / name).write_text(text.replace(old, new, 1), encoding="utf-8")
            return change

        def without_line(name, start):
            def change(folder):
                lines = (folder / name).read_text(encoding="utf-8").splitlines(keepends=True)
                kept = [line for line in lines if not line.startswith(start)]
                self.assertLess(len(kept), len(lines), f"The change of {name} must apply")
                (folder / name).write_text("".join(kept), encoding="utf-8")
            return change

        def without_wrapper_class(folder):
            with zipfile.ZipFile(folder / "gradle/wrapper/gradle-wrapper.jar", "w") as jar:
                jar.writestr("empty.txt", "")

        def without_integrity(folder):
            path = folder / "web/package-lock.json"
            lock = json.loads(path.read_text(encoding="utf-8"))
            next(entry for name, entry in lock["packages"].items() if name and "integrity" in entry).pop("integrity")
            path.write_text(json.dumps(lock), encoding="utf-8")

        def other_version(folder):
            path = folder / "web/package.json"
            manifest = json.loads(path.read_text(encoding="utf-8"))
            manifest["dependencies"][next(iter(manifest["dependencies"]))] = "0.0.0"
            path.write_text(json.dumps(manifest), encoding="utf-8")

        holds = (CloneTest, "test_the_clone_holds_the_commit_and_nothing_else")
        wrapper = (BuildInputTest, "test_the_gradle_wrapper_comes_with_the_clone_and_pins_its_distribution")
        backend = (BuildInputTest, "test_the_backend_resolves_its_dependencies_from_lockfiles")
        frontend = (BuildInputTest, "test_the_frontend_installs_exactly_its_lockfile")
        images = (BuildInputTest, "test_compose_and_the_dockerfiles_use_only_pinned_or_own_images")
        changes = [
            ("secret name", holds, lambda folder: (folder / "infra/deploy.pem").write_text("synthetic\n"), "A key, an environment file"),
            ("absolute link", holds, lambda folder: (folder / "docs/host").symlink_to("/etc/hostname"), "docs/host links outside the clone"),
            ("link above the root", holds, lambda folder: (folder / "docs/up").symlink_to("../../other"), "docs/up links outside the clone"),
            ("excluded file", holds, lambda folder: (folder / "docs/kept.log").write_text("synthetic\n"), "A versioned file is one that .gitignore excludes"),
            ("wrapper that cannot run", wrapper, lambda folder: (folder / "gradlew").chmod(0o644), "gradlew must be versioned as an executable"),
            ("wrapper without its class", wrapper, without_wrapper_class, "GradleWrapperMain.class"),
            ("distribution without its checksum", wrapper,
             without_line("gradle/wrapper/gradle-wrapper.properties", "distributionSha256Sum"), "The distribution needs its checksum"),
            ("module without its lockfile", backend, lambda folder: (folder / "beds/gradle.lockfile").unlink(), "beds has no lockfile"),
            ("repository of one computer", backend, replaced("build.gradle.kts", "\nsubprojects {", "\nrepositories { mavenLocal() }\nsubprojects {"),
             "The build reads something that only one computer has"),
            ("package without its checksum", frontend, without_integrity, "not fixed to the public registry"),
            ("manifest ahead of its lockfile", frontend, other_version, "package-lock.json is behind package.json"),
            ("Compose image without a digest", images, lambda folder: self.unpin(folder / "compose.yaml"), "These images are not pinned by digest"),
            ("base image without a digest", images, lambda folder: self.unpin(folder / "web/Dockerfile"), "These images are not pinned by digest"),
        ]
        with tempfile.TemporaryDirectory(prefix="clean-clone-control-") as scratch:
            folder, commit = clone(ROOT, Path(scratch))

            def check(test):
                case = test[0](test[1])
                case.clone, case.commit, case.names = folder, run("git", "-C", str(folder), "rev-parse", "HEAD").strip(), versioned(folder)
                case.texts = texts(folder, case.names)
                getattr(case, test[1])()

            for test in (holds, wrapper, backend, frontend, images):
                check(test)
            for label, test, change, expected in changes:
                with self.subTest(label):
                    change(folder)
                    run("git", "-C", str(folder), "add", "--all", "--force")
                    run("git", "-C", str(folder), "commit", "-q", "-m", "control")
                    try:
                        with self.assertRaisesRegex(AssertionError, re.escape(expected)):
                            check(test)
                    finally:
                        run("git", "-C", str(folder), "reset", "-q", "--hard", commit)

    def unpin(self, path):
        text = path.read_text(encoding="utf-8")
        changed = re.sub(r"@sha256:[0-9a-f]{64}", "", text, count=1)
        self.assertNotEqual(changed, text, "The change must apply")
        path.write_text(changed, encoding="utf-8")


if __name__ == "__main__":
    unittest.main()
