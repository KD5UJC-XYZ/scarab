# SPDX-License-Identifier: Apache-2.0
"""haskell_definitions: which declarations make a unit, their keys, their lines and their digests (synthetic
Haskell in the shapes the reference's modules use)."""
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import haskell_definitions as hd


def keys(source: str) -> list[str]:
    return [u.key for u in hd.read(source).units]


def unit(source: str, key: str) -> hd.Unit:
    return {u.key: u for u in hd.read(source).units}[key]


MODULE = '''{-# LANGUAGE DataKinds #-}
{-# LANGUAGE TypeFamilies #-}

-- | A module.
module Ouroboros.Consensus.Shelley.Ledger.Mempool (
    GenTx (..)
  , leiosQuorumPossible
  , (<+>)
) where

import Data.Word (Word32)
import qualified Data.Map as Map

{-------------------------------------------------------------------------------
  Capacity
-------------------------------------------------------------------------------}

-- | Whether the committee can reach a quorum.
leiosQuorumPossible ::
  forall proto mk.
  TickedLedgerState (ShelleyBlock proto DijkstraEra) mk ->
  Bool
leiosQuorumPossible st =
  seated >= threshold -- the seats with a key
 where
  seated = 1
  threshold = 2

perTxOverhead :: Word32
perTxOverhead = 4

{-# INLINE perTxOverhead #-}

infixl 6 <+>
(<+>) :: Int -> Int -> Int
x <+> y = x + y

data family GenTx blk

data instance GenTx (ShelleyBlock proto era) = ShelleyTx !TxId !(Tx era)
  deriving stock Generic

deriving anyclass instance NoThunks (GenTx (ShelleyBlock proto era))

instance (ShelleyCompatible proto era) => LedgerSupportsMempool (ShelleyBlock proto era) where
  applyTx = applyShelleyTx
  txForgetValidated (ShelleyValidatedTx txid vtx) =
    ShelleyTx txid vtx

instance InjectRuleFailure "LEDGERS" ConwayUtxoPredFailure ConwayEra where
  injectFailure = LedgerFailure

instance InjectRuleFailure "LEDGER" ConwayUtxoPredFailure ConwayEra where
  injectFailure = LedgerFailure . injectFailure

class (Eq a) => MaxTxSizeUTxO a where
  maxTxSizeUTxO :: a -> Int

newtype RefScriptSize = RefScriptSize {unRefScriptSize :: Int}

type Measure = (Int, Int)

type family TxMeasure blk

type role Tagged nominal

data Tagged a = Tagged

pattern Zero :: Int
pattern Zero = 0

foreign import ccall unsafe "hs_bls_verify" c_verify :: Int -> IO Int
'''


class UnitsTest(unittest.TestCase):
    def test_the_keys_of_each_kind_of_declaration(self):
        self.assertEqual(keys(MODULE), [
            'module', 'value leiosQuorumPossible', 'value perTxOverhead', 'value <+>', 'type GenTx',
            'instance data GenTx (ShelleyBlock proto era)', 'instance NoThunks (GenTx (ShelleyBlock proto era))',
            'instance LedgerSupportsMempool (ShelleyBlock proto era)',
            'instance InjectRuleFailure "LEDGERS" ConwayUtxoPredFailure ConwayEra',
            'instance InjectRuleFailure "LEDGER" ConwayUtxoPredFailure ConwayEra',
            'type MaxTxSizeUTxO', 'type RefScriptSize', 'type Measure', 'type TxMeasure', 'type Tagged',
            'pattern Zero', 'value c_verify'])
        self.assertEqual(hd.read(MODULE).unread, ())

    def test_a_signature_its_equations_pragmas_and_fixity_are_one_unit(self):
        source = MODULE.split('\n')
        overhead = unit(MODULE, 'value perTxOverhead')
        self.assertEqual(len(overhead.lines), 3)
        self.assertIn('{-# INLINE perTxOverhead #-}', source[overhead.lines[2][0] - 1])
        operator = unit(MODULE, 'value <+>')
        self.assertEqual([source[first - 1] for first, _ in operator.lines],
                         ['infixl 6 <+>', '(<+>) :: Int -> Int -> Int', 'x <+> y = x + y'])
        self.assertEqual(unit(MODULE, 'type Tagged').kind, 'data')
        self.assertEqual(len(unit(MODULE, 'type Tagged').lines), 2)

    def test_the_module_header_ends_where_its_export_list_closes_and_keeps_the_pragmas(self):
        header = unit(MODULE, 'module')
        self.assertEqual(header.lines, ((1, 1), (2, 2), (5, 9)))

    def test_a_comment_reflow_or_reindentation_keeps_the_digest_and_a_code_change_changes_it(self):
        base = unit(MODULE, 'value leiosQuorumPossible').digest
        edits = [
            MODULE.replace('-- the seats with a key', '-- {- reworded -} seats'),
            MODULE.replace('  seated >= threshold', '  seated\n    >= threshold'),
            MODULE.replace('-- | Whether the committee can reach a quorum.', '{- | Whether\n  it can. -}'),
        ]
        for edited in edits:
            self.assertEqual(unit(edited, 'value leiosQuorumPossible').digest, base)
        self.assertNotEqual(unit(MODULE.replace('threshold = 2', 'threshold = 3'),
                                 'value leiosQuorumPossible').digest, base)

    def test_a_literal_is_code_and_hides_what_looks_like_a_comment_or_a_bracket(self):
        source = 'f :: String\nf = "a -- b {- c ("\n\ng :: Char\ng = \'(\'\n\nh :: Int\nh = 1\n'
        self.assertEqual(keys(source), ['value f', 'value g', 'value h'])
        self.assertNotEqual(unit(source, 'value f').digest,
                            unit(source.replace('-- b', '--  b'), 'value f').digest)

    def test_an_operator_made_of_dashes_is_not_a_comment(self):
        source = '(-->) :: Int -> Int -> Int\na --> b = a\n\nx :: Int\nx = 1 --> 2\n'
        self.assertEqual(keys(source), ['value -->', 'value x'])
        self.assertNotEqual(unit(source, 'value x').digest, unit(source.replace('--> 2', '--> 3'), 'value x').digest)

    def test_nested_block_comments_and_primes(self):
        source = "{- outer {- inner -} still a comment\nx = 1 -}\nf' :: Int\nf' = 'a' `seq` 2\n"
        self.assertEqual(keys(source), ["value f'"])

    def test_cpp_lines_belong_to_the_declaration_they_sit_in_or_the_next(self):
        source = ('module M where\n\n#if __GLASGOW_HASKELL__ >= 910\nf :: Int\nf = 1\n#else\nf :: Int\nf = 2\n#endif\n'
                  '\ng :: Int\ng =\n#if X\n  1\n#else\n  2\n#endif\n')
        read = hd.read(source)
        self.assertEqual(read.unread, ())
        self.assertEqual([u.key for u in read.units], ['module', 'value f', 'value g'])
        self.assertEqual(unit(source, 'value g').lines, ((11, 11), (12, 17)))
        self.assertEqual(unit(source, 'value f').lines, ((3, 4), (5, 6), (7, 7), (8, 9)))

    def test_a_string_gap_and_where_at_column_zero_continue_the_declaration(self):
        source = ('module M\nwhere\n\nmsg :: String\nmsg = "first \\\n\\second"\n\nn :: Int\nn = 1\n')
        self.assertEqual(keys(source), ['module', 'value msg', 'value n'])

    def test_template_haskell_splices_and_standalone_kind_signatures(self):
        source = ("type T :: Type -> Type\ndata T a = T a\n\nmakeLenses ''T\n\n$(deriveJSON defaultOptions ''T)\n")
        self.assertEqual(keys(source), ['type T', "splice makeLenses ''T", "splice $(deriveJSON defaultOptions ''T)"])
        self.assertEqual(unit(source, 'type T').kind, 'data')

    def test_quasi_quotes_are_literals_only_where_the_extension_is_on(self):
        source = '{-# LANGUAGE QuasiQuotes #-}\nmodule M where\n\nq :: String\nq = [r|-- not a comment|]\n'
        self.assertNotEqual(unit(source, 'value q').digest,
                            unit(source.replace('not a comment', 'not  a comment'), 'value q').digest)

    def test_indented_code_before_any_declaration_is_unread(self):
        self.assertEqual(hd.read('  x = 1\n\ny :: Int\ny = 2\n').unread, (1,))

    def test_a_cpp_pair_of_one_definition_is_one_unit(self):
        source = '#if A\nf :: Int\nf = 1\n#else\nf :: Int\nf = 2\n#endif\n'
        self.assertEqual(keys(source), ['value f'])


class TestNamesTest(unittest.TestCase):
    def test_tasty_and_hspec_names(self):
        source = ('tests :: TestTree\ntests = testGroup "Mempool"\n  [ testCase "capacity is zero" test1\n'
                  '  , testProperty "fresh max" prop1\n  ]\n\nspec :: Spec\nspec = describe "LEDGERS" $ do\n'
                  '  it "refuses an oversized block" $ pure ()\n  prop "round trips" $ \\x -> x == x\n')
        read = hd.read(source)
        names = {u.key: hd.test_names(u) for u in read.units}
        self.assertEqual(names['value tests'], ('Mempool', 'capacity is zero', 'fresh max'))
        self.assertEqual(names['value spec'], ('LEDGERS', 'refuses an oversized block', 'round trips'))


if __name__ == '__main__':
    unittest.main()
