### Added (conformance)

- The conformance runner and publisher record which Plutus evaluator wrote a report: `run.py --evaluator`, the
  evaluator in each provenance, and reports of an evaluator other than the production one published beside the
  production reports under names of their own (`latest/<scenario>.<evaluator>.json.gz`), scored by the site's rules
  in a section of their own. The production evaluator's report names, which the site reads, do not change.
