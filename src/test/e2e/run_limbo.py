"""Start a packaged Limbo fork twice against the same disposable Velocity data."""
import argparse
from pathlib import Path
import shutil

from run_velocity import download_jar, java_environment, prepare_velocity, running_velocity


LIMBO_API_URL = "https://github.com/Elytrium/LimboAPI/releases/download/1.2.0/limboapi-1.2.0.jar"
LIMBO_API_SHA = "25582ebf5567fec1c20a03ad2c6e01fa05911a76749c67e7b0192acf508f7d31"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("plugin", choices=["limboauth", "limbofilter"])
    plugin = parser.parse_args().plugin
    build = Path.cwd() / "build"
    candidates = [
        jar for jar in (build / "libs").glob(f"{plugin}-*.jar")
        if not jar.name.endswith(("-sources.jar", "-javadoc.jar", "-plain.jar"))
    ]
    assert len(candidates) == 1, f"Expected one packaged {plugin} JAR, found {candidates}"
    directory = prepare_velocity(build)
    plugins = directory / "plugins"
    download_jar(LIMBO_API_URL, LIMBO_API_SHA, plugins / "limboapi.jar")
    shutil.copy(candidates[0], plugins)
    config = plugins / plugin / "config.yml"
    marker = 'prefix: "Disposable 26.3"'
    for phase in ("first", "restarted"):
        with running_velocity(directory, java_environment(), phase, require_callback=False):
            assert config.stat().st_size > 0, f"{plugin} did not initialize"
        # Collections can change order on save. A custom setting must survive a real reload.
        lines = config.read_text().splitlines()
        if phase == "first":
            indexes = [i for i, line in enumerate(lines) if line.startswith("prefix: ")]
            assert len(indexes) == 1, f"No unique prefix in {config}"
            lines[indexes[0]] = marker
            config.write_text("\n".join(lines) + "\n")
        else:
            assert marker in lines, f"{plugin} discarded the custom prefix after restart"
        log = (directory / f"velocity-{phase}.log").read_text(errors="replace")
        assert "[limboapi]: Loaded!" in log and log.count(f"Loaded plugin {plugin} ") == 1, log[-12000:]
        if plugin == "limboauth":
            assert (plugins / plugin / "limboauth-v2.mv.db").stat().st_size > 0
        print(f"PASS {plugin} initialized and stopped cleanly ({phase})", flush=True)


if __name__ == "__main__":
    main()
