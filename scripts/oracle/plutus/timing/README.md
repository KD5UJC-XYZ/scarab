# Evaluation time of the reference

Times the reference's evaluator on the programs of `BuiltinTimeMain`: `deserialiseScript` and
`evaluateScriptRestricting` of the released plutus-ledger-api 1.70.0.0, GHC 9.10.3 with the packages'
default optimisation and the native cryptography libraries. It is not the official node's binary, and it
runs no ledger rule. A program whose spent units differ from Scarab's is reported as an error, not timed, and
the exit status is then nonzero, as it is when no program was given.

Build the [context oracle's image](../context/README.md), then, from the repository root:

```sh
docker build -f scripts/oracle/plutus/timing/Dockerfile -t scarab-plutus-timing:local .
```

Write the requests with `BuiltinTimeMain export [name ...] > requests.jsonl` (its Scaladoc says how it is
run) and time them, here with 2 warm-up passes and 7 reported ones:

```sh
docker run --rm -i --network none scarab-plutus-timing:local 2 7 < requests.jsonl
```

Each line of the output names a program and its times in nanoseconds, a pass running every program once.
