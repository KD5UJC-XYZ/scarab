### Fixed (forging keys, #1830)

- The VRF, KES, operational certificate and BLS key files are read as the reference reads them with aeson: of a repeated
  key the first value counts, input after the envelope is refused once its fields are read, and nesting has no limit.
- A key file that is refused is reported without any of its text, which could be a part of the key.
