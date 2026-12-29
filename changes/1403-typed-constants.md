### Changed (plutus, #1403)

- A script constant that is a long list of a nested type decodes faster: the Flat decoder no longer compares the type of
  each element with the list's, since the compiler knows they agree (`Constant.Typed`). The constants, the refusals and
  the costs are the same.
