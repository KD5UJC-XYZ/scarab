<!-- SPDX-License-Identifier: Apache-2.0 -->
# Scarab: towards an agreement layer for agents and businesses settled on Cardano

**Full draft of a treasury withdrawal proposal, December 2026.** By James Aman, KD5UJC.XYZ LLC. This is a draft for feedback and hasn’t been filed.

Three things are still open, and I’ll settle them before I file:

- **Administrator:** I’ve asked Intersect to act as administrator. It hasn’t agreed yet.
- **Outside assurer:** I need to name the independent engineer who will confirm each milestone. I estimate US$15,000 for this work, and I don’t have a quote yet.
- **Milestone values:** the amount released at each milestone depends on how the administrator pays the security reviewer.

## Summary

I’m asking for 4,240,000 ada (US$530,000 at US$0.125 per ada) over six months to audit Scarab and build OttoChannels, an open-source agreement layer on Cardano. It lets software agents, businesses and people commit to agreements with several steps and several parties, run them off-chain, and release value on Cardano according to the outcome.

The aim is to enable new business opportunities on Cardano, and the node is the first step. Scarab is an independent Cardano node in functional Scala that I started in October and have built without outside funding. It has synced mainnet from genesis to the tip and produces blocks on three test networks: Preprod, the Musashi testnet for Leios, and Quantum-Dingo, an experimental post-quantum testnet.

The money buys two public results. One is an agreement layer that can run beside any Cardano node. The other is an independent node that has been through an outside security review and is ready for mainnet. The review is the largest cost, at 47% of the budget. I would like the administrator to pay the reviewer directly, and part of the review covers how agreements settle on Cardano.

**Why fund something new now?** Nearly half of this request secures software that already exists. The new part starts from a working prototype, OttoChain, and a rules language I’ve already built. It stays on testnets and ends after six months with a public recommendation, which can be to stop.

## 1. The problem and the evidence

Software agents can already pay for a single request. The [x402 specification](https://github.com/x402-foundation/x402) has a payment scheme for Cardano, and its transfer methods include Masumi’s escrow. Work that takes several steps is harder. The parties need terms they can all read, conditions that release payment, a record of who approved what, and a way to settle a dispute.

**Cardano teams have raised this need.** In February 2026, [IOG reported](https://www.iog.io/news/hydra-adoption-phase) that Masumi’s priorities for Hydra include “dispute-compatible smart contract execution”. It wrote that the use case “requires conditional logic, dispute resolution, and high transaction volume”, and that “transaction fees and eight-minute confirmation times on layer 1 make granular payments economically infeasible”.

The current tools each cover a part. [Masumi’s escrow](https://github.com/masumi-network/masumi-payment-service) handles payment for a task, with disputes resolved by an administrator. [Hydra](https://github.com/cardano-scaling/hydra) gives fast settlement for a known group, where [every participant reacts to every transaction](https://www.iog.io/news/implementing-hydra-heads-the-first-step-towards-the-full-hydra-vision). An agreement with many steps, roles and approvals needs something on top.

Businesses have the same need. Construction lenders release funds in stages, against inspections, invoices and lien waivers ([US bank examiners’ handbook on commercial real estate lending](https://www.occ.gov/publications-and-resources/publications/comptrollers-handbook/files/commercial-real-estate-lending/pub-ch-commercial-real-estate.pdf)). Several organizations have to agree on the state of the work, and no single one of them is the natural owner of the record.

**Demand is early, and this work is built to test it.** [TRM Labs](https://www.trmlabs.com/trm-tech-blog/whos-actually-paying-measuring-ai-agent-payments-onchain) counted about US$25.6 million of x402 payments from May 2025 to its September 2026 report, after screening out artificial activity, and put the part driven by agents at 0.6% to 7.5%. I haven’t found a proven market for agreements between several parties. Hosted services on Cardano can also close: [Blockfrost’s mainnet service ends on January 31, 2027](https://blog.blockfrost.io/blockfrost-is-shutting-down/). So this proposal stays on testnets, puts customer interviews inside the funded work, and ends with a public recommendation to continue, change direction or stop.

## 2. The product: OttoChannels

I call these agreements **smart workflows**. They’re like smart contracts, but with more structure: a smart contract is a set of methods to call, while a smart workflow is a state machine. It lists the parties, the steps, who may approve each step, and what each outcome pays. The rules are written as JSON that people, auditors and software can all read, and every party runs the same rules and gets the same answer. The text a person or an agent reads is exactly what runs, with no compiled form in between. Every program has one canonical form, and it’s never compiled to bytecode or machine code, so an agent can reason about exactly what will run before it signs.

OttoChannels is built from two Apache-2.0 projects of mine. [OttoChain](https://github.com/scasplte2/ottochain) is the prototype: it runs agreements as state machines today, but it was built for a different network and an earlier rules language. [DiLF4S](https://github.com/KD5UJC-XYZ/dilf4s) is the toolkit that OttoChannels is built with. Its rules language, the JLVM, has Scala, Rust and TypeScript versions that agree on all 3,764 shared test cases as of December 25.

**What this request pays to build:** an agreement engine for Cardano that keeps OttoChain’s design, the Cardano validators that hold and release funds, the hosted service, and the metering interface. OttoChain’s example agreements are checked again before reuse, because the current JLVM can give an older program a different answer.

### How an agreement runs

1. The parties lock funds in a Cardano script and sign the opening terms.
2. They move through the steps off-chain, and each step is recorded and signed.
3. When a step moves value, a Cardano transaction carries it out. Generic Plutus validators check the signatures, the agreed state and the deadlines.
4. The agreement closes with a final payout. If someone submits an old state, another party can answer with a newer one.

There is no token, no new consensus network and no separate chain. New kinds of agreement don’t need new on-chain code, because every template uses the same validators.

**Hosted first.** Version one runs as a service, so parties don’t have to stay online. The operator puts the steps in order. Moving value needs the signatures of the parties it affects, and a timeout lets any party close and recover its remaining share if the operator stops. These are design goals. They are set out in a written threat model, checked in the design review and tested on a testnet. The same validators also support agreements where every party signs every state, with no operator. That is where later versions are headed: from one operator, to a committee, to none.

**Metering that works with any payment method.** Each step reports what it cost to run, in units fixed by the rules rather than by the operator. Any party can replay the step and check the number. A separate adapter then turns that cost into a payment. This term delivers the interface and one adapter, for ada. Others, such as x402, can follow.

**Works beside any node.** The layer connects to Cardano through a small prototype interface. Scarab will serve it directly, and an adapter will run the same agreement beside cardano-node. I will submit a Cardano Problem Statement so that other teams can shape the interface.

## 3. First use cases

**Agent tasks with conditions and disputes.** A buyer’s agent hires a seller’s agent for a job in three stages. Each stage has a deadline, a fee and an agreed test. If the test passes, that stage is paid. If the parties disagree, the agreement moves to an arbiter they named at the start, and only the disputed stage waits. This is the lead example, because Cardano’s agent teams have already described the need.

**Construction loan payments.** The builder requests a payment, the inspector reports, and the lender approves. Documents stay off-chain, and in a first pilot the money keeps moving through banks while the agreement records each approval. I have contacts in the industry, and none of them have committed yet.

Correct execution can’t prove that an inspection happened or that an agent’s work was good. Those facts still depend on named, accountable people or tests, and each agreement says who they are.

## 4. Working with other projects

| Project | What it does | How this layer relates |
| --- | --- | --- |
| [Hydra](https://github.com/cardano-scaling/hydra) | Runs Cardano’s own ledger off-chain for a known group | Follows its settlement pattern, with agreement rules in place of ledger rules |
| [Hydrozoa](https://github.com/cardano-hydrozoa/hydrozoa) (Gummiworm protocol) | State channels that can host different ledgers | The first host I’ll evaluate for agreements, with this project’s own validators as the fallback |
| [Masumi](https://github.com/masumi-network/masumi-payment-service) | Escrow and payments for agent tasks | Complements it with agreements that have several steps and parties |
| [Scalus](https://github.com/scalus3/scalus) | A Scala 3 platform for building Cardano contracts | Scarab can already run it as a second Plutus engine. Work is in progress to integrate its ledger rules library, so one node application can run in a Scalus mode or its native mode |
| [x402](https://github.com/x402-foundation/x402) on Cardano | Payment for a single request | A payment method the metering interface can use later |
| [Subbit](https://github.com/kompact-io/subbit-xyz) | One-way payment channels | Another payment method for frequent small charges |
| [Midgard](https://anastasia-labs.github.io/midgard/midgard.pdf) | A rollup with open membership | A different balance, since agreements here involve known parties |

My longer goal is to be a part of a complete stack for working on Cardano: a node, a contract language, a layer 2 and the services on top. I’d rather collaborate on what other teams are pursuing than recreate it. I already take part in the [node conformance working group](https://github.com/pragma-org/node-diversity-conformance), where alternative-node teams define shared tests, and I’ll continue to contribute to CPSs and CIPs where I am able. No part of the budget depends on another team. If one of the projects above turns out to be a better host for agreements than the design proposed here, the closeout report will say so.

## 5. Business model and life after the grant

**What stays open:** the engine, the templates, the validators, the metering interface and the developer tools, all under Apache-2.0. Anyone can run the service.

**What an operator can charge for:** the metered steps of an agreement, hosting and availability, watching an agreement for a party that is offline, and support for businesses that adopt a template.

**Who might pay first:** agent platforms on Cardano, developers who want escrow for multi-step work, and businesses with approvals that cross company lines. The interviews in milestone A3 test this. I’m not giving prices or revenue targets, because I have no evidence for them yet.

**What happens if an operator stops.** Customers need a way out before they need a reason to use it. The interface between customer and operator is published, so another operator can take over or a customer can host its own. Every agreement can close on Cardano without the operator’s help after its timeout.

After six months I will report what was delivered and ask to be judged on it. There is no automatic renewal. Later work would need a new request, a paying partner, or both. If nothing further is funded, I intend to keep Scarab compatible with public networks as best I can.

## 6. Why I think I can deliver

I have worked on blockchain systems since 2015, and much of that work has been close to Cardano. As co-founder and CTO of Topl from 2017 to 2023, I led the design of its proof-of-stake protocol, [Ouroboros Taktikos](https://james.aman.ws/assets/Taktikos-Regularizing-PoS-BlockSys2023.pdf), which builds on the same family of protocols that secures Cardano. I also led the implementation of its cryptography, nodes and developer tools. In 2021, Topl was a founding member of the UTXO Alliance with IOG, Ergo and Nervos, and [IOG’s announcement](https://www.iog.io/news/utxo-alliance-fostering-innovation-and-collaboration-across-the-blockchain-space) quotes me on what extended UTXOs make possible. In 2022, IOG invited me to Edinburgh to speak about the alliance at its Cardano community event. I lectured on blockchains at Rice University from 2020 to 2024, and my most recent role, from 2023, is Scala protocol engineering at Constellation Network. Scarab brings that experience to Cardano itself. More is on [my site](https://james.aman.ws/).

By December 3, Scarab had taken about 250 hours of my time and about US$1,000 of AI services. So far it has these results:

| Area | Result | Source |
| --- | --- | --- |
| Mainnet | Genesis to the tip in 26 h 21 min, in one uninterrupted run. The reference node beside it on the same machine took 42 h 38 min. Scarab used more processor cores and memory to do it | [Run record](../performance/mainnet-follower.md#73-mainnet-from-genesis-to-the-tip-on-one-build-uninterrupted-25) |
| Ledger state | The mainnet ledger data compared equalled the reference at all 467 epoch boundaries, from the start of Shelley to December 15 | [Evidence log 6](../compatibility/evidence-log-6.md) |
| Preprod | 132 blocks from October 23 to December 5 | [Pool page](https://kleioscan.com/#/preprod/pool/pool1n022s787uapjqzv6x0dvgeqf2q6f86alw55rw3r494pmznzw8dp) |
| Leios | Certificates exchanged with other pools in both directions on the Musashi testnet on December 7 | [Blocks 16,501](https://kleioscan.com/#/musashi-w49/block/16501) and [17,457](https://kleioscan.com/#/musashi-w49/block/17457) |
| Post-quantum | Produces blocks on Quantum-Dingo, an experimental public testnet run by Blink Labs, from a prototype branch | Record to be published with the filed version |
| Plutus | 1,009 of 1,009 upstream conformance cases passed from text | [Conformance results](../plutus-conformance.md) |

The node also helps the product. Fast sync makes it quicker to set up and recover a machine that hosts agreements, and working on both sides lets me test the interface between them without waiting on another team.

**How it is built.** The code is written entirely by AI coding agents. I set the requirements, direct the architecture, approve design decisions and judge the test results. Automated checks compare Scarab’s ledger state with the reference node’s, and mainnet readiness still depends on an independent review.

## 7. Plan and milestones

Two tracks run side by side under one lead. I expect the node track to settle into review within about a month, which frees most of my time for agreements. The node track also integrates a KES agent, which keeps block-signing keys in a separate process.

| Milestone | Months | Accepted when |
| --- | --- | --- |
| **A1. Agreement design** | 1 to 2 | The threat model, settlement design, metering interface and OttoChannels engine design are published, and the independent design review has been answered |
| **A2. Agreements on a testnet** | 2 to 5 | The OttoChannels engine passes its published tests. A three-party hosted agreement and a two-party agreement without an operator each complete every step from opening to final payout. Failure tests pass, one agreement runs beside cardano-node, and the agent-task and construction templates are published |
| **A3. Customers and recommendation** | 2 to 6 | At least 10 interviews are completed and their findings are published, with a testnet pilot if a partner commits, and a recommendation to continue, change or stop |
| **N1. Freeze and start the review** | 1 | The reviewer reproduces the build and an agreed part of the evidence |
| **N2. Leios** | 1 to 4, then to closeout | A Scarab pool runs on each deployed Leios network, with scenarios and results published |
| **N3. Node review and retest** | 1 to 3.5 | Findings are resolved and retested. An open critical or high finding blocks release |
| **N4. Mainnet readiness** | 3 to 4.5 | The retest is complete, operations are rehearsed on Preprod, and mainnet validation is repeated on the reviewed version |
| **N5. Stability and closeout** | 2 to 6 | A 30-day stability run, the handover package and the final accounts are published, with a record of the CPS and CIP contributions made during the term |

Scripts hold test funds only in this term. A mainnet pilot would need a full code audit and a separate request.

## 8. Security review

The review reserve is US$250,000, and it is a ceiling. Written bids set the final price. Peer node projects approved in 2026 budgeted US$500,000 each for outside reviews ([Dingo](https://github.com/blinklabs-io/treasury-proposal/blob/main/docs/proposal.md), [Amaru](https://www.cardanokorea.com/governance/proposal/134)), so this review is aimed at the parts where a mistake would do the most harm:

- **Signing and secrets:** how keys are created, used, replaced and erased.
- **Native code:** memory handling and input checks in the libraries Scarab calls.
- **Consensus and storage:** whether Scarab could disagree with the network, or recover badly after a restart.
- **Hostile input:** oversized or malformed messages, and attempts to isolate or overload the node.
- **Supply chain and operations:** dependencies, release permissions and recovery steps.

The reserve also covers a retest of the fixes, a second look at the Leios changes near closeout, and the design review of the agreement layer in milestone A1. A full audit of the on-chain code belongs to a later request, before any mainnet pilot.

Reviewers are compared on written scope, effort, schedule, exclusions, independence and time reserved for the retest. If bids show that a proper review costs more than the reserve and contingency can cover, the scope, timing or request is revised in public. Mainnet readiness is never accepted without the review. The scope, findings and retest results are published, with security details held back where needed.

## 9. Budget

| Item | US dollars | Share | Track |
| --- | --- | --- | --- |
| Independent security review and retest | 250,000 | 47% | Mostly node, with the agreement design review |
| Lead engineer, full time for six months | 125,000 | 24% | Both, mostly building OttoChannels once the node review starts |
| Specialist engineering, against written scopes | 35,000 | 7% | Both |
| Outside assurer to confirm milestones (estimate) | 15,000 | 3% | Both |
| Contingency, returned if unused | 50,000 | 9% | Review bids and exchange rate only |
| Infrastructure | 25,000 | 5% | Both |
| Administration, about 3% | 16,000 | 3% | Shared |
| Independent audits of the use of funds | 14,000 | 3% | Shared |
| **Total** | **530,000** | **100%** |  |

Shares are rounded. The outside assurer’s US$15,000 is my own estimate, not a quote. The lead rate is US$250,000 a year with everything included, in line with other Cardano node projects funded in 2026. No past work is paid for.

**A fixed amount of ada.** The request is 4,240,000 ada at US$0.125 per ada. If ada rises, the surplus goes back to the treasury at closeout. If it falls, I won’t ask for more. A shortfall uses the contingency first, then specialist work and infrastructure, and never the review. If engineering has to be cut, node milestones come before agreement milestones. If the money can’t cover the review, work stops and unspent funds go back to the treasury.

## 10. Administration and reporting

I’ve asked Intersect to act as administrator. It hasn’t agreed yet, and I won’t file until an administrator is settled. This section describes how it would work under Intersect’s published rules. KD5UJC.XYZ LLC receives the funds and delivers the work, and I lead delivery. I can request a payment, but I can’t approve one.

| Role | What it does |
| --- | --- |
| Delivery lead | Does the work, asks for payments and reports every month |
| Administrator | Holds the ada in a Cardano contract, checks each milestone and approves its release |
| Outside assurer | Confirms that each milestone after the first is complete and good enough. Independent of me, with no Intersect committee seat |
| Security reviewer | Reviews the code and design on a written scope, and has no role in the money |
| Fund auditor | Checks how the money was used, at the midpoint and at closeout |

**Independent audits of the money.** US$14,000 is set aside for this, as Article II, Section 7(4) of the [Cardano Constitution](https://cardano.org/constitution/) requires. It pays for an audit at the midpoint and another at closeout, by a party independent of me and of the administrator.

**How a payment is released.** I submit a milestone form with its evidence. The outside assurer confirms the milestone, and the administrator gives the final sign-off. The contract then releases the funds once the payment date is reached.

**The review reserve.** I want the reviewer paid directly, so that I never control that money.

**Safeguards on the ada.** Funds waiting to be spent stay in separate accounts that anyone can audit. They aren’t delegated to a stake pool, and their vote is set to abstain. Unused funds return to the treasury within 30 days of closeout, or automatically when the contract expires.

**Extra time.** If the outside review runs late, N3 and N4 can be extended without more money, and my pay still stops at six months.

**Reporting.** Monthly reports cover spending, results, problems and what comes next. Every milestone has published evidence tied to a specific version of the code.

**Funding history.** Neither I nor KD5UJC.XYZ LLC has received treasury ada or other funding for this work in the past 24 months. A Catalyst Fund 10 proposal for a Scala node was not approved.

## 11. Risks and closeout

| Risk | Response |
| --- | --- |
| Demand doesn’t appear | Interviews start in month two, and a recommendation to change or stop is an accepted result |
| Customers depend on one operator | Published interface, self-hosting, and closing on Cardano after a timeout |
| The review costs more or runs late | Bids come first, changes are made in public, and only time can be extended |
| The review finds serious problems | Time and money are reserved for fixes and a retest, and release waits |
| One lead engineer | Public code, written procedures, a handover package and a capped specialist budget |
| Two tracks at once | Node work settles into review within about a month, and agreements never hold up mainnet readiness |
| Building the OttoChannels engine takes longer than planned | The prototype and rules language already exist, the design is published by month two, and any cut in scope is made in public |
| The reference node changes | Each test campaign is tied to a stated version, and important changes are published |
| Unreviewed cryptography | It stays on testnets in this term |
| The ada price falls | A fixed request, a set order for cuts and a monthly check |
| Treasury room or its limit changes | Checked again just before filing. The filing will say which limit and budget area the request counts against |

At closeout the code, tests and guides stay public under Apache-2.0. The handover package covers how to build, release, run and recover Scarab, what is known to be missing, and how to repeat the evidence. The final report states what ongoing maintenance would cost.

## Questions you might have

**Why another node, when Cardano has already funded others?** Each independent node tests the shared rules in a different way and lowers the risk that one bug affects everyone. Nearly half of this request pays for an outside review of a node that already exists.

**Why put the agreement layer and the node in one request?** The node is the first step and the agreement layer is what brings new use to Cardano. Working on both lets me test the interface between them quickly. The two stay separable: the layer also runs beside cardano-node, and node milestones come first if money runs short.

**Why not just use Hydra?** Hydra runs Cardano’s own ledger off-chain. OttoChannels runs agreements as state machines that people and agents can read directly, and settles them on Cardano. It follows Hydra’s settlement pattern, and I’ll evaluate an existing state channel project as the host before relying on my own validators.

**The code is written by AI. Is that safe?** It isn’t something to take on trust. The results are compared with the reference node, the tests are public, and mainnet readiness waits for an independent review and a retest of every critical or high finding.

**What if you step away?** All the code is public under Apache-2.0, there is a capped budget for specialist engineers, and the work ends with a handover package that lets someone else build, run and maintain it.

**Why ask now?** The prototype and the node both exist, Leios is being tested now, and agent payments are early enough that shared, open standards can still shape them. The request is limited to six months and ends with a public recommendation.

The filed version will add the technical appendices: the comparison with other nodes, the detailed settlement design and the full evidence tables.
