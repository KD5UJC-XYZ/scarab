### Fixed (Leios, #1566)

- The certifying blocks a start forgets are forgotten by the received-block log itself, as the reference's VolatileDB forgets them: every read of the log, the relay's included, answers as though it did not hold them (the reference's announcer lookup, which still answers them, is not mirrored, #1566) until one is delivered again, which writes nothing and is traced as `readmittedForgottenBlock` (Debug); the blocks forgotten are those of the log's index, and a collection that deletes a block's file ends its forgetting.
