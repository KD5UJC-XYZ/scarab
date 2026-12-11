### Added (Leios, #1589)

- A certifying block whose claim the certificate precheck does not record is traced with why (`leiosClaimNotRecorded`, Info: recorded already, rejected and how, its predecessor's committee not known, or no verdict), so that a rejected claim is seen before such a rejection refuses the block at arrival as the reference does at w49.
