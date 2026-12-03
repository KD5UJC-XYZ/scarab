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
      # It sets every category at once, so a single category naming a locale this glibc does not have leaves all of
      # them at C. Unless `locale charmap` prints exactly UTF-8 on its two streams together (no locale set, a locale
      # this glibc does not have, as in a minimal container, or a category it cannot set, which it reports on its
      # standard error), set LC_ALL to C.UTF-8.
      shellHook = ''
        if [ "$(${pkgs.glibc.bin}/bin/locale charmap 2>&1)" != UTF-8 ]; then
          export LC_ALL=C.UTF-8
        fi
      '';
    };
  };
}
