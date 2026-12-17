### Fixed (logging, #1153)

- The human log format (`--log-stdout human`, `--log-stderr human`, `--log-file-format human`) writes a string value
  that holds a control character (C0, DEL or C1: a newline, a carriage return, a tab, the escape that starts a terminal
  sequence) quoted and escaped, as Haskell's `show` writes a string (`\n`, `\ESC`, `\DEL`), as the reference's human
  format writes a handshake refusal. A control character in a text a peer chose, such as a handshake refusal's, can no
  longer start a log line of its own, overwrite the visible line or send a sequence to the terminal that shows the log.
  A value with no control character is written as before, Unicode line separators included, which some viewers break
  lines on (#1825); the `json` and `cardano` formats are unchanged.
