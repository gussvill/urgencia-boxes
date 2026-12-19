"""imageInventoryTest: the images that the repository builds or runs are exactly the ones of docs/imagenes.md.

Each image is read from the files of the tree: the Compose files, the Dockerfiles, scripts/build-images.sh, which builds
the own images, infra/plan.json, with what the publication ships and the scanner it runs, and the list of images that
docs/setup.md fetches. Docker Compose also resolves its files, which takes the command but neither its daemon nor the
network. Nothing is pulled or built.
"""

import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
INVENTORY = "docs/imagenes.md"
HEADER = ["Imagen", "Clase", "Origen", "Base", "Uso"]
CLASSES = ("propia", "publicación", "tercero", "base", "herramienta")
NONE = "—"
REGISTRIES = {"docker.io": "Docker Hub", "ghcr.io": "GitHub Container Registry"}
# Outputs of a build and installed packages, which .gitignore keeps out of the repository.
SKIPPED = {".git", ".gradle", ".idea", ".kotlin", ".vite", "__pycache__", "build", "coverage", "dist", "node_modules", "runs"}
COMPOSE = re.compile(r"(?:^|/)(?:docker-)?compose[^/]*\.ya?ml$")
DOCKERFILE = re.compile(r"(?:^|/)(?:Dockerfile|Dockerfile\.[^/]+|[^/]+\.Dockerfile)$")
IMAGE_LINE = re.compile(r"(?m)^\s+image:\s*[\"']?([^\s\"'#]+)")
FROM_LINE = re.compile(r"(?im)^\s*FROM\s+(?:--\S+\s+)*(\S+)(?:\s+AS\s+(\S+))?")
PROFILES = re.compile(r"(?m)^\s+profiles:\s*\[([^\]]*)\]")
NAME = r"(?:[a-z0-9]+(?:[._-][a-z0-9]+)*/)*[a-z0-9]+(?:[._-][a-z0-9]+)*"
TAG = r"[A-Za-z0-9_][A-Za-z0-9._-]{0,127}"
REFERENCE = re.compile(rf"(?P<name>{NAME}):(?P<tag>{TAG})@sha256:[0-9a-f]{{64}}")
VERSION = re.compile(r"\d+(?:\.\d+)*(?:-[a-z0-9]+(?:[.-][a-z0-9]+)*)?")
OWN = re.compile(r"urgency-[a-z]+:local")
# Whatever carries a digest or the name of an own image, wherever the tree writes it.
MENTION = re.compile(rf"((?<![\w./-]){NAME}(?::{TAG})?@sha256:[0-9a-f]{{64}}|(?<![\w.-])urgency-[a-z]+:local\b)")


def tree(root):
    """Relative names of the files of the tree, without outputs of a build or installed packages."""
    for folder, folders, names in os.walk(root):
        folders[:] = sorted(name for name in folders if name not in SKIPPED)
        for name in sorted(names):
            yield Path(folder, name).relative_to(root).as_posix()


def read(root, name):
    return (root / name).read_text(encoding="utf-8")


def text_of(root, name):
    """The text of a file, or None for a binary one (a NUL byte in its first 8 KiB) or a link."""
    path = root / name
    if path.is_symlink() or not path.is_file():
        return None
    data = path.read_bytes()
    return None if b"\0" in data[:8192] else data.decode("utf-8", errors="replace")


def found(pattern, text):
    """The first group of each match with its line number."""
    return [(text.count("\n", 0, match.start(1)) + 1, match[1]) for match in pattern.finditer(text)]


def from_lines(text):
    """The images of the FROM lines of a Dockerfile with their line, leaving out the earlier stages it builds on."""
    stages, images = set(), []
    for match in FROM_LINE.finditer(text):
        image, alias = match[1], match[2]
        if image.lower() not in stages:
            images.append((text.count("\n", 0, match.start(1)) + 1, image))
        if alias:
            stages.add(alias.lower())
    return images


def registry(image):
    first, _, rest = image.partition("/")
    host = first if rest and ("." in first or ":" in first or first == "localhost") else "docker.io"
    return REGISTRIES.get(host, host)


def compose_images(root):
    """Each image that a Compose file of the tree names, with the places that name it."""
    images = {}
    for name in tree(root):
        if COMPOSE.search(name):
            for number, image in found(IMAGE_LINE, read(root, name)):
                images.setdefault(image, []).append(f"{name}:{number}")
    return images


def inventory(root):
    """The rows of the table «Imágenes» of the inventory, by image, and what is wrong with the table."""
    path = root / INVENTORY
    if not path.is_file():
        return {}, [f"{INVENTORY} is missing"]
    lines = path.read_text(encoding="utf-8").splitlines()
    if "## Imágenes" not in lines:
        return {}, [f"{INVENTORY} has no section «Imágenes»"]
    table = []
    for number, line in enumerate(lines[lines.index("## Imágenes") + 1:], lines.index("## Imágenes") + 2):
        if line.startswith("|"):
            table.append((number, [cell.strip() for cell in line.strip().strip("|").split("|")]))
        elif table:
            break
    if len(table) < 2 or table[0][1] != HEADER:
        return {}, [f"{INVENTORY}: the table must have the columns {' | '.join(HEADER)}"]
    rows, problems = {}, []
    for number, cells in table[2:]:
        image = re.fullmatch(r"`([^`\s]+)`", cells[0])
        if len(cells) != len(HEADER) or image is None:
            problems.append(f"{INVENTORY}:{number}: a row has five cells and one image between backticks")
            continue
        kind, origin, base, use = (cell.replace("`", "") for cell in cells[1:])
        if image[1] in rows:
            problems.append(f"{INVENTORY}:{number}: {image[1]} is listed twice")
        if kind not in CLASSES:
            problems.append(f"{INVENTORY}:{number}: {image[1]} has the unknown class {kind!r}")
        if not use:
            problems.append(f"{INVENTORY}:{number}: {image[1]} does not say what it is for")
        rows[image[1]] = (kind, origin, base)
    if not rows:
        problems.append(f"{INVENTORY} lists no image")
    return rows, problems


def observed(root):
    """Each image that the tree builds or runs, with the class, origin and base that follow from the files, the places
    that name it and what cannot be classified."""
    images, places, problems = {}, {}, []
    bases = {}
    for name in tree(root):
        if DOCKERFILE.search(name):
            bases[name] = from_lines(read(root, name))
            for number, image in bases[name]:
                places.setdefault(image, []).append(f"{name}:{number}")

    def base_of(dockerfile):
        return bases[dockerfile][-1][1] if bases.get(dockerfile) else NONE

    script = read(root, "scripts/build-images.sh")
    services = re.search(r"(?m)^services=\(([^)]*)\)", script)
    for service in services[1].split() if services else []:
        image = f"urgency-{service}:local"
        places.setdefault(image, []).append("scripts/build-images.sh")
        images[image] = ("propia", f"{service}/Dockerfile", base_of(f"{service}/Dockerfile"))
    plan = json.loads(read(root, "infra/plan.json"))
    for key, entry in plan.get("images", {}).items():
        image = f"urgency-{key}:local"
        places.setdefault(image, []).append("infra/plan.json")
        if image in images:
            continue
        if entry.get("context"):
            dockerfile = f"{entry['context']}/Dockerfile"
            images[image] = ("publicación", dockerfile, base_of(dockerfile))
        else:
            images[image] = ("publicación", "copia de " + " ".join(entry.get("base") or [NONE]), NONE)
    for image, where in compose_images(root).items():
        places.setdefault(image, []).extend(where)
        if image in images:
            continue
        if OWN.fullmatch(image):
            problems.append(f"{image}: {', '.join(where)} runs it, but nothing here builds it")
            images[image] = ("unbuilt", NONE, NONE)
        else:
            images[image] = ("tercero", registry(image), NONE)
    for image in sorted({image for found_bases in bases.values() for _, image in found_bases} - {"scratch"}):
        images.setdefault(image, ("base", registry(image), NONE))
    scanner = plan.get("scanner")
    if scanner:
        places.setdefault(scanner, []).append("infra/plan.json")
        images.setdefault(scanner, ("herramienta", registry(scanner), NONE))
    return images, places, problems


def inventory_problems(root):
    """What the inventory lists that the tree does not build or run, what it leaves out and what it classifies wrong."""
    rows, problems = inventory(root)
    images, places, unbuilt = observed(root)
    problems += unbuilt
    for image in sorted(images.keys() - rows.keys()):
        problems.append(f"{image}: {', '.join(places[image])} uses it, but {INVENTORY} does not list it")
    for image in sorted(rows.keys() - images.keys()):
        problems.append(f"{image}: {INVENTORY} lists it, but nothing here builds or runs it")
    for image in sorted(rows.keys() & images.keys()):
        if rows[image] != images[image]:
            problems.append(f"{image}: {INVENTORY} says {' / '.join(rows[image])}, the files say {' / '.join(images[image])}")
    return problems


def pinning_problems(root):
    """Images from a registry that are not fixed by a version and a sha256 digest."""
    rows, _ = inventory(root)
    images, places, _ = observed(root)
    problems = []
    for image in sorted(images.keys() | rows.keys()):
        if OWN.fullmatch(image):
            continue
        where = ", ".join(places.get(image, [INVENTORY]))
        reference = REFERENCE.fullmatch(image)
        if reference is None:
            problems.append(f"{image} ({where}): not pinned by a version and a sha256 digest")
        elif not VERSION.fullmatch(reference["tag"]):
            problems.append(f"{image} ({where}): the tag {reference['tag']} is not a version")
    return problems


def mention_problems(root):
    """Images with a digest or with an own name that a file of the tree writes and that nothing builds or runs."""
    images, _, _ = observed(root)
    problems = []
    for name in tree(root):
        text = text_of(root, name) if name != INVENTORY else None
        for number, image in found(MENTION, text or ""):
            if image not in images:
                problems.append(f"{name}:{number}: names {image}, which nothing here builds or runs")
    return problems


def fetch_problems(root):
    """The setup guide fetches every image from a registry that a start or a build needs, and nothing else."""
    images, _, _ = observed(root)
    block = re.search(r"(?m)^for ref in \\\n(.*?)^do$", read(root, "docs/setup.md"), re.S)
    if block is None:
        return ["docs/setup.md has no list of images to fetch (for ref in ... do)"]
    listed = [token for token in block[1].split() if token != "\\"]
    needed = {image for image, (kind, _, _) in images.items() if kind in ("tercero", "base")}
    problems = [f"docs/setup.md fetches {image} twice" for image in sorted({i for i in listed if listed.count(i) > 1})]
    problems += [f"docs/setup.md fetches {image}, which no start or build uses" for image in sorted(set(listed) - needed)]
    problems += [f"docs/setup.md does not fetch {image}, which a start or a build needs" for image in sorted(needed - set(listed))]
    return problems


def build_problems(root):
    """The own images are built here, without network, from their Dockerfiles, and the publication ships the same bases."""
    script = read(root, "scripts/build-images.sh")
    services = re.search(r"(?m)^services=\(([^)]*)\)", script)
    if services is None:
        return ["scripts/build-images.sh has no list of services to build"]
    problems = []
    if not re.search(r"(?m)^\s*docker build\b[^\n]*--pull=false[^\n]*--network=none", script):
        problems.append("scripts/build-images.sh must build with --pull=false and --network=none")
    if '"urgency-$service:local"' not in script:
        problems.append("scripts/build-images.sh does not tag urgency-SERVICE:local")
    plan = json.loads(read(root, "infra/plan.json")).get("images", {})
    for service in services[1].split():
        if service not in plan:
            problems.append(f"infra/plan.json does not publish urgency-{service}:local")
    for key, entry in plan.items():
        context = entry.get("context") or (key if key in services[1].split() else None)
        if context is None:
            continue
        dockerfile = root / context / "Dockerfile"
        if not dockerfile.is_file():
            problems.append(f"{context}/Dockerfile is missing")
            continue
        bases = [image for _, image in from_lines(dockerfile.read_text(encoding="utf-8"))]
        if entry.get("base") != bases:
            problems.append(f"infra/plan.json gives {key} the base {entry.get('base')}, {context}/Dockerfile builds on {bases}")
    return problems


def problems(root):
    """Everything that the files alone show wrong, without Docker."""
    return (inventory_problems(root) + pinning_problems(root) + mention_problems(root) + fetch_problems(root)
            + build_problems(root))


def resolve(root, files, profiles):
    """The model of Docker Compose for some of its files, with every profile on. It needs the command, not the daemon."""
    environment = {key: value for key, value in os.environ.items() if not key.startswith(("COMPOSE_", "URGENCY_", "BEDS_"))}
    environment.update(URGENCY_PUBLIC_HOST="demo.example.invalid", URGENCY_SECRETS_DIR="/keys")
    arguments = ["docker", "compose", "--env-file", os.devnull, *[part for name in files for part in ("-f", str(root / name))],
                 *[part for profile in profiles for part in ("--profile", profile)], "config", "--format", "json"]
    result = subprocess.run(arguments, env=environment, capture_output=True, text=True, timeout=60)
    if result.returncode:
        raise AssertionError(f"Compose could not resolve {', '.join(files)}: {result.stderr.strip()}")
    return json.loads(result.stdout)


def compose_problems(root):
    """What Docker Compose resolves from its files that their text does not write, and own images that it may pull or build."""
    names = [name for name in tree(root) if COMPOSE.search(name)]
    profiles = sorted({profile.strip().strip("\"'") for name in names
                       for listed in PROFILES.findall(read(root, name)) for profile in listed.split(",") if profile.strip()})
    images, _, _ = observed(root)
    resolved, problems = set(), []
    for files in [["compose.yaml"]] + [["compose.yaml", name] for name in names if name != "compose.yaml"]:
        for service, entry in resolve(root, files, profiles)["services"].items():
            resolved.add(entry.get("image"))
            if "build" in entry:
                problems.append(f"Compose builds {service} itself ({', '.join(files)})")
            if images.get(entry.get("image"), ("",))[0] == "propia" and entry.get("pull_policy") != "never":
                problems.append(f"Compose may pull {service} ({', '.join(files)})")
    if resolved != set(compose_images(root)):
        problems.append("Compose resolves other images than its files write")
    return problems


class InventoryTest(unittest.TestCase):
    def test_the_inventory_lists_each_image_once_with_a_known_class(self):
        rows, problems = inventory(ROOT)
        self.assertEqual(problems, [])
        kinds = [kind for kind, _, _ in rows.values()]
        self.assertEqual(kinds.count("propia"), 4, "The product has four own images")
        self.assertTrue(all(OWN.fullmatch(image) for image, (kind, _, _) in rows.items() if kind in ("propia", "publicación")))

    def test_the_inventory_is_exactly_what_the_tree_builds_and_runs(self):
        self.assertEqual(inventory_problems(ROOT), [])


class PinningTest(unittest.TestCase):
    def test_every_image_from_a_registry_is_pinned_by_version_and_digest(self):
        self.assertEqual(pinning_problems(ROOT), [])

    def test_every_image_the_tree_names_is_built_or_run_here(self):
        self.assertEqual(mention_problems(ROOT), [])


class BuildTest(unittest.TestCase):
    def test_the_own_images_are_built_here_from_their_dockerfiles_without_network(self):
        self.assertEqual(build_problems(ROOT), [])

    def test_the_setup_guide_fetches_every_image_from_a_registry_that_a_start_needs(self):
        self.assertEqual(fetch_problems(ROOT), [])


class ComposeTest(unittest.TestCase):
    def test_compose_resolves_the_same_images_and_never_pulls_an_own_one(self):
        self.assertIn("compose.yaml", list(tree(ROOT)))
        self.assertEqual(compose_problems(ROOT), [])


class ControlTest(unittest.TestCase):
    """The checks refuse what they must: a copy of the files they read, changed one way at a time."""

    def test_an_unpinned_extra_missing_or_misplaced_image_is_refused(self):
        rows, _ = inventory(ROOT)
        run = compose_images(ROOT)
        third = next(image for image, (kind, _, _) in sorted(rows.items()) if kind == "tercero" and image in run)
        base, dockerfile = next((image, name) for name in tree(ROOT) if DOCKERFILE.search(name)
                                for _, image in from_lines(read(ROOT, name)) if image in rows and rows[image][0] == "base")
        web_base = from_lines(read(ROOT, "web/Dockerfile"))[-1][1]
        # Written in two parts, so that the mentions of this file stay those of the tree.
        digest, unbuilt = "@sha256:" + "0f" * 32, "urgency-" + "cache:local"
        extra_row = f"| `busybox:1.37{digest}` | tercero | Docker Hub | {NONE} | Nada |\n"
        changes = [
            ("compose image without a digest", "compose.yaml", lambda text: text.replace(third, third.split("@")[0]),
             third.split("@")[0] + " (compose.yaml"),
            ("Dockerfile base without a digest", dockerfile, lambda text: text.replace(base, base.split("@")[0]),
             base.split("@")[0] + f" ({dockerfile}"),
            ("floating tag", "compose.yaml", lambda text: text.replace(third, third.split(":")[0] + ":latest" + digest),
             "the tag latest is not a version"),
            ("extra image in compose", "compose.yaml",
             lambda text: text.replace("services:\n", f"services:\n  cache:\n    image: redis:8.4{digest}\n", 1),
             f"redis:8.4{digest}: compose.yaml:"),
            ("extra row in the inventory", INVENTORY,
             lambda text: text.replace("| --- | --- | --- | --- | --- |\n", "| --- | --- | --- | --- | --- |\n" + extra_row, 1),
             f"busybox:1.37{digest}: {INVENTORY} lists it, but nothing here builds or runs it"),
            ("missing row in the inventory", INVENTORY,
             lambda text: "".join(line for line in text.splitlines(keepends=True) if not line.startswith(f"| `{third}`")),
             f"{third}: compose.yaml"),
            ("own image that nothing builds", "docs/setup.md", lambda text: text + f"\n`{unbuilt}`\n",
             f"names {unbuilt}, which nothing here builds or runs"),
            ("publication on another base", "infra/plan.json", lambda text: text.replace(web_base, web_base.split(":")[0] + ":1.0" + digest, 1),
             "infra/plan.json gives web the base"),
            ("class of another use", INVENTORY, lambda text: text.replace(f"| `{third}` | tercero |", f"| `{third}` | base |", 1),
             f"{third}: {INVENTORY} says base / "),
            ("unknown class", INVENTORY, lambda text: text.replace(f"| `{third}` | tercero |", f"| `{third}` | otra |", 1),
             f"{third} has the unknown class 'otra'"),
            ("image missing from the setup guide", "docs/setup.md", lambda text: text.replace(third, "", 1),
             f"docs/setup.md does not fetch {third}"),
            ("image that the setup guide fetches for nothing", "docs/setup.md",
             lambda text: text.replace("for ref in \\\n", f"for ref in \\\n  busybox:1.37{digest} \\\n", 1),
             f"docs/setup.md fetches busybox:1.37{digest}, which no start or build uses"),
            ("build with network", "scripts/build-images.sh", lambda text: text.replace("--network=none", "", 1),
             "scripts/build-images.sh must build with"),
        ]
        resolved_changes = [
            ("own image that Compose may pull", "compose.yaml", lambda text: text.replace("pull_policy: never", "pull_policy: always"),
             "Compose may pull app (compose.yaml)"),
            ("own image that Compose builds", "compose.yaml",
             lambda text: text.replace("    image: urgency-app:local\n", "    image: urgency-app:local\n    build: ./app\n", 1),
             "Compose builds app itself (compose.yaml)"),
        ]
        changes = [(*change, problems) for change in changes] + [(*change, compose_problems) for change in resolved_changes]
        with tempfile.TemporaryDirectory(prefix="image-inventory-control-") as folder:
            copy = Path(folder)
            for name in tree(ROOT):
                if (COMPOSE.search(name) or DOCKERFILE.search(name)
                        or name in (INVENTORY, "docs/setup.md", "scripts/build-images.sh", "infra/plan.json")):
                    (copy / name).parent.mkdir(parents=True, exist_ok=True)
                    shutil.copyfile(ROOT / name, copy / name)
            self.assertEqual(problems(copy) + compose_problems(copy), [], "The unchanged copy must pass")
            for label, name, change, expected, check in changes:
                with self.subTest(label):
                    original = read(copy, name)
                    changed = change(original)
                    self.assertNotEqual(changed, original, "The change must apply")
                    (copy / name).write_text(changed, encoding="utf-8")
                    try:
                        found_problems = check(copy)
                    finally:
                        (copy / name).write_text(original, encoding="utf-8")
                    self.assertTrue(any(expected in problem for problem in found_problems), f"{expected!r} not in {found_problems}")


if __name__ == "__main__":
    unittest.main()
