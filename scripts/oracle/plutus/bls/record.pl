# SPDX-License-Identifier: Apache-2.0
# Prints what the oracle in this image was built from, as Cabal resolved it, and fails unless each part is the pinned one.
# Run by the Dockerfile after the build, in /source, with the digest of the parent image.
use strict;
use warnings;
use JSON::PP;

my %pinned = (
    plutusCommit       => '507cab8cf6192e5143f12be5b2d3005a2928dc6d',
    plutusCore         => '1.70.0.0',
    cardanoCryptoClass => '2.5.0.0',
    blstCommit         => '6d960cd05d6fe2b5bc9ba161edf0c1a131b87c4c',
    blstVersion        => '0.3.15',
);

sub output { my $text = qx($_[0]); die "failed: $_[0]\n" if $?; chomp $text; return $text }
sub content { open my $file, '<', $_[0] or die "$_[0]: $!\n"; local $/; return scalar <$file> }
sub only { my ($what, @found) = @_; die scalar(@found) . " of $what, not one\n" if @found != 1; return $found[0] }

my $base = shift // '';
die "no digest of the parent image\n" unless $base =~ /^sha256:[0-9a-f]{64}$/;

# The packages the executable was linked with, by their unit ids, and the same library beneath plutus-core.
my $plan = decode_json(content('dist-newstyle/cache/plan.json'));
my %unit = map { $_->{id} => $_ } @{ $plan->{'install-plan'} };
my $oracle = only('the oracle', grep { ($_->{'component-name'} // '') eq 'exe:scarab-plutus-oracle' } values %unit);
my %direct;
push @{ $direct{ $_->{'pkg-name'} } }, $_ for map { $unit{$_} } @{ $oracle->{depends} };
my $core = only('plutus-core', grep { ($_->{'component-name'} // '') eq 'lib' } @{ $direct{'plutus-core'} // [] });
my $crypto = only('cardano-crypto-class', @{ $direct{'cardano-crypto-class'} // [] });
die "plutus-core has another cardano-crypto-class\n" unless grep { $_ eq $crypto->{id} } @{ $core->{depends} };

# The version of libblst that Cabal took from pkg-config when it built that unit.
my $store = "$ENV{HOME}/.local/state/cabal/store";
my $hashed = content(only("the store's $crypto->{id}", glob("$store/ghc-*/$crypto->{id}/cabal-hash.txt")));
my ($blst) = $hashed =~ /^pkg-config-deps:.*\blibblst ([0-9.]+)/m or die "no libblst in cabal-hash.txt\n";

# The archive is the one built from the checkout, and it holds blst's plain code beside its ADX code, which only
# -D__BLST_PORTABLE__ gives.
output('cmp /tmp/blst/libblst.a /usr/local/lib/libblst.a');
my $symbols = output('nm /usr/local/lib/libblst.a 2>/dev/null');
$symbols =~ / T \Q$_\E$/m or die "libblst.a without $_ is not the portable build\n" for qw(mul_mont_384 mulx_mont_384);

my %found = (
    plutusCommit       => output('git rev-parse HEAD'),
    plutusCore         => $core->{'pkg-version'},
    cardanoCryptoClass => $crypto->{'pkg-version'},
    blstCommit         => output('git -C /tmp/blst rev-parse HEAD'),
    blstVersion        => $blst,
);
$found{$_} eq $pinned{$_} or die "$_ is $found{$_}, not the pinned $pinned{$_}\n" for sort keys %pinned;
print JSON::PP->new->canonical->pretty->encode(
    { %found, blstFlags => '-D__BLST_PORTABLE__', cardanoCryptoClassUnit => $crypto->{id}, oracleBaseImage => $base });
