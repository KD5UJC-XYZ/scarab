# SPDX-License-Identifier: Apache-2.0
{
  perSystem = {
    config,
    pkgs,
    scalaToolchain,
    ...
  }: {
    devShells.default = pkgs.mkShell {
      packages = [
        scalaToolchain.jdk
        scalaToolchain.sbt
        pkgs.git
        pkgs.curl
        pkgs.python3
        config.treefmt.build.wrapper
      ];
      JAVA_HOME = "${scalaToolchain.jdk}";
      # The JDK takes its file-name encoding from the effective character-type locale as this shell's glibc sees it.
      # When that is not UTF-8 (no locale set, or one this glibc does not have, as in a minimal container), set
      # LC_ALL to C.UTF-8: the JDK sets every category at once, and one unavailable locale makes all of them fail.
      shellHook = ''
        if [ "$(${pkgs.glibc.bin}/bin/locale charmap 2>/dev/null)" != UTF-8 ]; then
          export LC_ALL=C.UTF-8
        fi
      '';
    };
  };
}
