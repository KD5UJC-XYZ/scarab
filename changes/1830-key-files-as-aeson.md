### Fixed (forging keys, #1830)

- The VRF, KES, operational certificate and BLS key files are read as the reference reads them with aeson: of a repeated
  key the first value counts, nesting has no limit, and input after the value is refused, in an envelope once its fields
  are read, in a BLS key file before any envelope of it is.
- An array of BLS keys with an element that is no envelope is refused for that element's fault, as rc-2026w51 does.
- A key file that is refused is reported without any of its content, which could be a part of the key: the message names
  the fault, its field or offset, and the envelope type expected.
