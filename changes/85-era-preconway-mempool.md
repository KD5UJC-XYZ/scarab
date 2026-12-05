### Changed (era types, #85)

- The mempool judges a transaction of Shelley, Allegra, Mary, Alonzo or Babbage by its era's rules on the era's
  types (the era's `ApplyTx`, LEDGER at the root), in place of the flat rules, as it judges Conway's: the
  transaction is read by its era's decoders, measured by its era's first measure, admitted with every check,
  and applied again on a new tip as the selected build's consensus applies it (11.1's `reapplyTx`; 11.2's and
  the Leios build's `reapplyValidatedTx`, which validates again in full under another major protocol version,
  and in Alonzo at another slot).
- A held transaction is brought into a later era before Conway, and a Babbage transaction into Conway, by the
  era types' translations under 11.1 and by the era's decoders under 11.2 and the Leios build, with no era
  comparison.
- Local submission writes the refusal of a transaction of those eras from the era rules' failures, each era's
  `ApplyTxError` constructor by constructor. The bytes are the reference's on every pre-Conway case of the
  refusal corpus, as before. These refusals change, each now as the reference writes it:
  - a wrong network's addresses are listed in the reference's order of addresses, a bootstrap address written
    again as the reference writes it, its encodings one entry (in Conway too);
  - an Alonzo output of lovelace only with a bootstrap address is written with the address written again, as
    the output holds it;
  - a Babbage transaction over its maximum execution units, refused by the mempool's measure, is nested
    through Babbage's UTXOW, Alonzo's and Shelley's, where it was written under Babbage's own UTXO failure;
  - an Alonzo transaction with a Plutus V1 script and a spent input missing no longer lists the script
    context's translation failure for that input, which the reference leaves out;
  - a sum past 2^64 - 1 in a value not conserved, which two outputs can make, is written whole;
  - an update proposal submitted after an epoch with no block is judged in the epoch of the slot, as the
    reference judges it, where the flat rule took the ledger state's: the voting period it is checked against,
    and whether it is refused with `PPUpdateWrongEpoch`, are the reference's.

  An integrity hash mismatch is written as before (Alonzo's `PPViewHashesDontMatch` below protocol version
  11, which every Alonzo and Babbage ledger is); the era's `ScriptIntegrityHashMismatch` of version 11 has an
  encoding too, which no submission of those eras reaches.
