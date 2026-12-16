# Homebrew formula for pouledroid. This repository doubles as its own tap:
#
#   brew tap skylekfr/pouledroid https://github.com/SkylekFR/Pouledroid
#   brew install pouledroid
#
# A release installs the prebuilt pouledroid.zip (plain JVM jars, the same on every OS); `url` and
# `sha256` are rewritten by .github/workflows/release.yml when a v* tag is pushed.
# `brew install --HEAD pouledroid` builds main from source with the Gradle wrapper instead.
class Pouledroid < Formula
  desc "Shared pool of Android emulators for AI agents, over MCP"
  homepage "https://github.com/SkylekFR/Pouledroid"
  url "https://github.com/SkylekFR/Pouledroid/releases/download/v0.3.0/pouledroid-0.3.0.zip"
  sha256 "0000000000000000000000000000000000000000000000000000000000000000"
  license "MIT"
  head "https://github.com/SkylekFR/Pouledroid.git", branch: "main"

  depends_on "openjdk@21"

  def install
    if build.head?
      ENV["JAVA_HOME"] = Language::Java.java_home("21")
      system "./gradlew", "installDist", "--no-daemon"
      libexec.install Dir["build/install/pouledroid/*"]
    else
      libexec.install "bin", "lib"
    end
    rm libexec/"bin/pouledroid.bat"
    (bin/"pouledroid").write_env_script libexec/"bin/pouledroid", "JAVA_HOME" => Language::Java.java_home("21")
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
    java17 = testpath/"jdk-17"
    (java17/"bin").mkpath
    (java17/"bin/java").write("#!/bin/sh\nexit 1\n")
    (java17/"bin/java").chmod 0755
    ENV["JAVA_HOME"] = java17.to_s
    assert_match "local", shell_output("#{bin}/pouledroid --help")
    # with no config, commands that need one explain what to do instead of crashing
    output = shell_output("POULEDROID_HOME=#{testpath} #{bin}/pouledroid doctor 2>&1", 1)
    assert_match "pouledroid local", output
  end
end
