-- The plutus-falcon-512 wrapper: a stateless lock, a Plutus V3 spending
-- validator that calls the candidate the way a real one would. `bench`
-- evaluates [[wrapper candidate] context] on the mock ScriptContexts of
-- `harness::iface::wrapper_cases` and reports the mean fee as
-- `fidelity_wrapper_fee` (never ranked). One example validator, not an
-- audited contract.
--
-- The lock holds `B pk`, an 897-byte Falcon-512 public key, as its inline
-- datum. To spend it, the redeemer is `B sig`, a 666-byte signature under pk
-- over blake2b_256(serialiseData(List [ownRef, List outputs])). Falcon is
-- stateless, so nothing is carried on. Steps, innermost last:
--   1. ctx's fields are [txInfo, redeemer, scriptInfo] (ctx's own tag is
--      not checked); scriptInfo must have tag 1, Constr 1 [ownRef, md], and
--      md tag 0, Constr 0 [datum] (any other tag of these two fails);
--   2. outputs = field 2 of txInfo (a Data list);
--   3. msg = blake2b_256(serialiseData(listData [ownRef, outputs]));
--   4. b = f datum (bData msg) redeemer;
--   5. unit if b is True, else error. Any other failure (a missing field, a
--      wrong kind of Data, a result that is not a bool) is an error too.
-- The judge reads wrapper.flat.hex, which is this text encoded:
--   judge/bin/uplc-judge import judge/wrapper/wrapper.uplc --out <file>
(program 1.1.0
  (lam f (lam ctx
    [(lam fields
      [(lam si
        (force [(force (builtin ifThenElse))
          [(builtin equalsInteger) (con integer 1) [(force (force (builtin fstPair))) si]]
          (delay
            [(lam sif
              [(lam ownRef
                [(lam md
                  (force [(force (builtin ifThenElse))
                    [(builtin equalsInteger) (con integer 0) [(force (force (builtin fstPair))) md]]
                    (delay
                      [(lam outputs
                        (force [(force (builtin ifThenElse))
                          [f
                            [(force (builtin headList)) [(force (force (builtin sndPair))) md]]
                            [(builtin bData)
                              [(builtin blake2b_256)
                                [(builtin serialiseData)
                                  [(builtin listData)
                                    [(force (builtin mkCons)) ownRef
                                      [(force (builtin mkCons)) outputs (con (list data) [])]]]]]]
                            [(force (builtin headList)) [(force (builtin tailList)) fields]]]
                          (delay (con unit ()))
                          (delay (error))]))
                       [(force (builtin headList))
                         [(force (builtin tailList))
                           [(force (builtin tailList))
                             [(force (force (builtin sndPair)))
                               [(builtin unConstrData) [(force (builtin headList)) fields]]]]]]])
                    (delay (error))]))
                 [(builtin unConstrData) [(force (builtin headList)) [(force (builtin tailList)) sif]]]])
               [(force (builtin headList)) sif]])
             [(force (force (builtin sndPair))) si]])
          (delay (error))]))
        [(builtin unConstrData)
          [(force (builtin headList)) [(force (builtin tailList)) [(force (builtin tailList)) fields]]]]])
      [(force (force (builtin sndPair))) [(builtin unConstrData) ctx]]])))
