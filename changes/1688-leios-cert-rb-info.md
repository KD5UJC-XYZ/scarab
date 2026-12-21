### Changed (Leios fetch, #1688)

- Under the Leios build a certifying block's certificate is checked against what validating its header revealed: the
  slot of its predecessor, the announcement it certifies and the committee of the view at its slot, as rc-2026w51
  does. The value is kept with the header until its block arrives. Before, it was looked up in the peer's header
  history when the block arrived, so a block whose predecessor the history no longer held was not checked then, and
  the endorser block it certifies was not focused.
- Each claim a certificate newly establishes is queued, and the fetch focuses the election of the endorser block it
  certifies in the order the claims were established, as rc-2026w51's Recovery Path does. The claims are kept by slot
  and hash, and are forgotten once the immutable tip passes their slot, in the step that forgets the acquired
  endorser blocks, so that no claim older than the tip is established after it.
- Under 11.1 and 11.2 a fetch request holds nothing of its headers, whose blocks carry no Leios certificate, and the
  fetch decision reads its candidate once.
- `leiosClaimNotRecorded` can name `NothingCertifiable`: a certifying block whose validated header revealed nothing
  to certify, which the reference refuses as `LeiosCertWithoutCommittee`.
