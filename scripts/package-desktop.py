#!/usr/bin/env python3
"""使用当前平台的 JDK 17 和 JavaFX 模块生成原生 Jimi 应用，不覆盖已有产物。"""
import argparse
import os
from pathlib import Path
import platform
import shutil
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parent.parent
MODULES = "java.se,jdk.unsupported,jdk.crypto.ec,jdk.jshell,jdk.compiler,jdk.zipfs,javafx.controls"


def run(*args, timeout=600):
    print("+", " ".join(map(str, args)), flush=True)
    subprocess.run(list(map(str, args)), cwd=ROOT, check=True, timeout=timeout)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--skip-build", action="store_true", help="复用 mvn -Pdesktop-dist package 产物")
    parser.add_argument("--destination", type=Path, default=ROOT / "target" / "desktop-dist")
    parser.add_argument("--installer", choices=["dmg", "pkg", "exe", "msi", "deb", "rpm"])
    parser.add_argument("--bundle-version", default="1.0.0", help="原生包构建版本，macOS 要求首位大于零；不改变 Jimi --version")
    args = parser.parse_args()
    system = platform.system()
    if args.installer and args.installer not in {"Darwin": ["dmg", "pkg"], "Windows": ["exe", "msi"], "Linux": ["deb", "rpm"]}.get(system, []):
        parser.error("安装包必须在目标操作系统上原生构建")
    destination = args.destination.resolve()
    if destination.exists():
        parser.error(f"产物目录已存在，请用 --destination 指定新目录：{destination}")
    java_home = os.environ.get("JAVA_HOME")
    suffix = ".exe" if system == "Windows" else ""
    def tool(name):
        candidate = Path(java_home) / "bin" / (name + suffix) if java_home else None
        found = str(candidate) if candidate and candidate.is_file() else shutil.which(name)
        if not found:
            parser.error(f"缺少 {name}，请安装完整 JDK 17 并设置 JAVA_HOME")
        return found
    java, jlink, jpackage = [tool(name) for name in ("java", "jlink", "jpackage")]
    version = subprocess.run([java, "-version"], capture_output=True, text=True, check=True)
    if 'version "17.' not in version.stderr:
        parser.error("桌面发行构建要求 JDK 17")
    if not args.skip_build:
        mvn = shutil.which("mvn.cmd" if system == "Windows" else "mvn")
        if not mvn:
            parser.error("未找到 Maven")
        run(mvn, "-Pdesktop-dist", "-DskipTests", "package")
    jars = [p for p in (ROOT / "target").glob("jimi-*.jar") if not p.name.endswith("-exec.jar")]
    if len(jars) != 1:
        parser.error("target 中必须恰好有一个普通 Jimi JAR；请先构建或清理旧版本构建产物")
    modules = ROOT / "target" / "desktop" / "modules"
    libraries = ROOT / "target" / "desktop" / "lib"
    if not modules.is_dir() or not libraries.is_dir():
        parser.error("缺少 desktop-dist 依赖，请先执行 mvn -Pdesktop-dist package")
    destination.mkdir(parents=True)
    input_dir = destination / "input"
    input_dir.mkdir()
    for jar in libraries.glob("*.jar"):
        shutil.copy2(jar, input_dir / jar.name)
    shutil.copy2(jars[0], input_dir / jars[0].name)
    runtime = destination / "runtime"
    run(jlink, "--module-path", modules, "--add-modules", MODULES, "--bind-services",
        "--strip-debug", "--no-header-files", "--no-man-pages", "--output", runtime)
    cli = destination / "cli.properties"
    cli.write_text("arguments=--ui desktop\nwin-console=true\n", encoding="utf-8")
    run(jpackage, "--type", "app-image", "--name", "JimiDesktop", "--dest", destination,
        "--input", input_dir, "--main-jar", jars[0].name,
        "--main-class", "io.leavesfly.jimi.JimiApplication", "--runtime-image", runtime,
        "--java-options", "--add-modules=" + MODULES,
        "--arguments", "--ui desktop", "--add-launcher", "jimi=" + str(cli),
        "--vendor", "Jimi", "--app-version", args.bundle_version)
    image = destination / ("JimiDesktop.app" if system == "Darwin" else "JimiDesktop")
    launcher = image / ("Contents/MacOS/jimi" if system == "Darwin" else "jimi.exe" if system == "Windows" else "bin/jimi")
    for option in ("--help", "--version"):
        try:
            run(launcher, option, timeout=30)
        except subprocess.CalledProcessError as error:
            if system != "Darwin" or error.returncode != -9:
                raise
            # macOS 新生成的 ad-hoc 映像可能在首次安全检查时被终止；不关闭系统校验。
            run("codesign", "--verify", "--deep", "--strict", image)
            print("首次启动被系统终止，签名校验通过后仅重试一次。", flush=True)
            time.sleep(2)
            run(launcher, option, timeout=30)
    if args.installer:
        run(jpackage, "--type", args.installer, "--name", "JimiDesktop", "--app-image", image,
            "--dest", destination / "installer", "--app-version", args.bundle_version)
    print(f"应用已生成：{image}\n终端入口：{launcher}\n签名、公证与其他平台验证由发布环境执行。")


if __name__ == "__main__":
    try:
        main()
    except (subprocess.CalledProcessError, subprocess.TimeoutExpired) as error:
        print(f"构建或启动验证失败：{error}", file=sys.stderr)
        sys.exit(1)
