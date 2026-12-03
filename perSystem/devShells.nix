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
      # Without a UTF-8 locale the JDK cannot encode non-ASCII file names, which the storage tests use (a minimal
      # container or CI image often sets none): use C.UTF-8 then, and keep any UTF-8 locale the caller set.
      shellHook = ''
        case "''${LC_ALL:-''${LC_CTYPE:-''${LANG:-}}}" in
          *[Uu][Tt][Ff]-8* | *[Uu][Tt][Ff]8*) ;;
          *) export LANG=C.UTF-8 LC_ALL=C.UTF-8 ;;
        esac
      '';
    };
  };
}
