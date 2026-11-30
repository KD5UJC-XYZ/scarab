### Fixed (Leios, #1566)

- A node restarted with its tip announcing an endorser block it had not fetched now fetches it, instead of parking on the block that certifies it. The certificate of each block added is prechecked and its claim recorded, and each certified endorser block is listed to fetch, as the reference's `precheckLeiosCert` and Recovery Path (`NodeKernel.leiosFocus`) do; the certifying blocks stored before a restart are prechecked at the start as well (an approved deviation). A recorded claim is logged as `leiosValidClaim`.
