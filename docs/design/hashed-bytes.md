# Hashed and signed bytes

**Status: Current.** It records which bytes Scarab hashes or signs. The rule itself is
[BYT-1](../design-rules.md#byt-1): hash and sign exactly the bytes the reference hashes and signs.

## The default: the bytes as received

Except where the next section says otherwise, the reference hashes and signs the bytes it received. Scarab
does the same, and keeps them beside every decoded value
([ADR 0013](../adr/0013-cbor-documents-are-an-index-over-the-input.md)). This covers:
- block bodies;
- transaction bodies, from Shelley on (a Byron transaction's id is a re-encoding, below);
- witness sets;
- scripts and datums;
- auxiliary data;
- a header's hash.

A re-encoding of any of these would give another hash whenever the sender's encoding was not canonical.

## Where the reference hashes or signs a re-encoding

These are the places known to Scarab where the reference encodes a value again before it hashes or signs it.
The rule requires Scarab to mirror each one at its site, citing the reference line; an entry says when Scarab
does not yet.

- **The KES signature of a Praos or TPraos block header** (Shelley to Conway) covers the header body
  encoded again, while the header's hash is over the bytes received: `getSignableRepresentation`
  (cardano-ledger f649f975 `libs/cardano-protocol/src/Cardano/Protocol/Praos/BlockHeader.hs:113-117`,
  `TPraos/BlockHeader.hs:170-171`; Scarab `HeaderBodyEncoding`). This entry does not cover Scarab's Leios
  header, which is signed over its body's bytes as received (`LeiosHeader.signable`).
- **A Byron address's root** is checked against a hash of the address's attributes encoded again
  (`checkAddrSpendingData`, cardano-ledger f649f975
  `eras/byron/ledger/impl/src/Cardano/Chain/Common/Address.hs:306-313`, hashed by `addressHash` in
  `Common/AddressHash.hs:16-25`; Scarab `ByronAddress.canonicalAttributes` and `ByronAddress.rootFor`).
- **A Byron transaction's id**, which keys the outputs it creates, is the hash of the transaction encoded
  again (`txOutputUTxO`, cardano-ledger f649f975 `eras/byron/ledger/impl/src/Cardano/Chain/UTxO/UTxO.hs:176-188`,
  the encoding at `UTxO/Tx.hs:102-108`), while its witnesses sign the hash of the bytes received
  (`recoverSigData`, `UTxO/TxWitness.hs:136-140`). The address stored with each output is encoded again too
  (`toCompactAddress`, `Common/Compact.hs:56-58`). Scarab does the same in `ByronLedger.applyTx` with
  `ByronCanonical.transaction`; `ByronTx.id` stays the hash of the bytes received, which the witnesses sign
  ([#966](https://github.com/KD5UJC-XYZ/scarab/issues/966)).

## Three questions about bytes at a boundary

[BYT-2](../design-rules.md#byt-2) asks what is derived from bytes, from which bytes, and who must agree. The
answers for a Praos block header, at the 11.1.3 pin (cardano-ledger f649f975, the decoder the corpus below
records), show why they are asked separately:

| Derived | From which bytes | Who must agree |
|---|---|---|
| The KES signature's message | the header body encoded again (the first entry above) | every node |
| The header's hash, which the next block names | the header's bytes as received | every node |
| Whether the header is a header at all | the decoder's verdict on the bytes as received ([the header decoding corpus](../../fixtures/reference/header-decoding/README.md)) | every node |
| What is stored and relayed | the header's bytes as received, kept whole inside the framing of the store and of ChainSync | every node that fetches the block or is sent its header |

One header therefore has one signed message, and each of its accepted encodings is hashed on its own. A
reader who knows only the first row cannot tell which encodings are accepted. A decoder that accepts one
encoding more, or one fewer, than the reference's gives another decoding verdict, and so another verdict on
the block wherever that encoding passes the checks that follow decoding on the side that accepts it.

A new entry needs the reference read at its pinned version first. Making this list something the
compiler enforces, by giving received bytes and re-encodings different types, is tracked in
[#971](https://github.com/KD5UJC-XYZ/scarab/issues/971).
