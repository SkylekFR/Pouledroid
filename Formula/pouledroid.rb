# Homebrew formula for pouledroid. This repository doubles as its own tap:
#
#   brew tap skylekfr/pouledroid https://github.com/SkylekFR/Pouledroid
#   brew install pouledroid
#
# `url` and `sha256` are rewritten by .github/workflows/release.yml when a v* tag is pushed.
class Pouledroid < Formula
  desc "Shared pool of Android emulators for AI agents, over MCP"
  homepage "https://github.com/SkylekFR/Pouledroid"
  url "https://github.com/SkylekFR/Pouledroid/archive/refs/tags/v0.2.0.tar.gz"
  sha256 "0000000000000000000000000000000000000000000000000000000000000000"
  license "MIT"
  head "https://github.com/SkylekFR/Pouledroid.git", branch: "main"

  depends_on "python@3.12"

  def install
    python = Formula["python@3.12"].opt_bin/"python3.12"
    system python, "-m", "venv", libexec
    # Dependencies (mcp, pydantic, pillow, ...) are installed from PyPI wheels. That is fine for
    # a tap; homebrew-core would require every dependency vendored as a source resource.
    system libexec/"bin/python", "-m", "pip", "install", "--no-cache-dir", "--upgrade", "pip"
    system libexec/"bin/python", "-m", "pip", "install", "--no-cache-dir", buildpath
    bin.install_symlink libexec/"bin/pouledroid"
  end

  def caveats
    <<~EOS
      First run (reuses Android Studio's SDK if you have one, creates the AVD and snapshot):
        pouledroid local --setup-only

      Then start the emulator pool, either in a terminal:
        pouledroid local
      or in the background, at login:
        brew services start pouledroid

      Connect your agents:
        claude mcp add --scope user --transport http pouledroid http://127.0.0.1:8765/mcp
    EOS
  end

  service do
    run [opt_bin/"pouledroid", "serve"]
    keep_alive crashed: true
    log_path var/"log/pouledroid.log"
    error_log_path var/"log/pouledroid.log"
  end

  test do
    assert_match version.to_s, shell_output("#{bin}/pouledroid --version") unless build.head?
    assert_match "local", shell_output("#{bin}/pouledroid --help")
    # with no config, commands that need one explain what to do instead of crashing
    output = shell_output("POULEDROID_HOME=#{testpath} #{bin}/pouledroid doctor 2>&1", 1)
    assert_match "pouledroid local", output
  end
end
