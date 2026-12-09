### Removed (era types, #85)

- The flat transaction rules' side of the suites that held the era rules of Shelley to Babbage to them: the
  suites of LEDGER, LEDGERS, UTXOW, UTXO, UTXOS, PPUP and DELEGS of those eras, the pre-Conway mempool's and the
  Alonzo balances hold the era rules to the flat rules' judgments, recorded once the two agreed and before the
  flat rules are deleted (`fixtures/pre-conway-flat-rules`): the failures whole in the era's types (a script
  by the request its evaluator is given and the hash it carries), the state after, the events, the counters and the
  era encoder's bytes. The flat rules themselves stay until the suites
  that test them alone are moved to the era rules.
- `MempoolEnv.txEnv`, the flat mempool's environment, which nothing in the node used, and the test pool that ran
  the flat LEDGER (`FlatPool`). Nothing the node does or stores changes.
