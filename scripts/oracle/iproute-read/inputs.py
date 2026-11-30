#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""The inputs of the iproute `readMaybe` oracle (README.md), one a line as the hex of their UTF-8 bytes.

    python3 inputs.py curated     the inputs of ReadIpSuite's table, in its order
    python3 inputs.py random      6,000 inputs drawn with the seed 1558: 4,000 strings of address
                                  characters, spaces and a few others, and 2,000 mutations of addresses

Pure standard library.
"""
import random
import sys

curated = ["1.2.3.4"," 1.2.3.4","1.2.3.4 ","  1.2.3.4  ","\t1.2.3.4","1.2.3.4\t","1.2.3.4\n","1.2.3.4.","01.2.3.4","1.02.3.4",
"0.0.0.0","0.0.0.0.","255.255.255.255","256.1.1.1","1.2.3","1.2.3.4.5","+1.2.3.4","-0.1.2.3","1.2.3.04","1..2.3","",
" ","a.b.c.d","1.2.3.4:3001","\uff11.2.3.4","1.2.3.4\u00a0","localhost","relay.example","1e1.2.3.4","999.1.1.1","00.1.2.3","0.1.2.3",
"::","::1","::1:",":1:2:3:4:5:6:7:8","1:2:3:4:5:6:7:8","1:2:3:4:5:6:7:8:9","1:2:3:4:5:6:7","1::","1::8","fe80::1","fe80::1%eth0",
"FE80::ABCD","2001:db8::192.0.2.1","::ffff:1.2.3.4","::ffff:0.0.0.0","1:2:3:4:5:6:1.2.3.4","::1.2.3.4","12345::1","::12345","1:::2",
":::","1::2::3"," ::1","::1 ","::1\t","\t::1","[::1]","::1.","::g","0:0:0:0:0:0:0:0","::0.0.0.0","1:2:3:4:5:6:7::","::2:3:4:5:6:7:8",
"1::2:3:4:5:6:7:8","::1\n","1:2::3:4","a:b:c:d:e:f:0:1","::ffff:1.2.3.4.","2001:db8:11e:c00:aa:bb:192.0.2.1","1.2.3.4::",
"::1:2","1:2:3:4:5:6:7:8 ","1:2:3:4:5:6:7:8:","::1::",":","::ffff:01.2.3.4","1::1.2.3.4","1:2:3:4:5:6:7:1.2.3.4","::1.2.3.4 ",
"0::","00000::1","::ffff:256.1.1.1","1:2:3:4:5::1.2.3.4","\u00a0::1","::\u00a0"]
rng = random.Random(1558)
alphabet = list("0123456789abcdefABCDEF:.:. \t\n%xg[]") + ["\u00a0"]
fuzz: list[str] = []
for _ in range(4000):
    n = rng.randint(0, 22)
    fuzz.append("".join(rng.choice(alphabet) for _ in range(n)))
# structured mutations of addresses
for _ in range(2000):
    base = rng.choice(["1.2.3.4","0.0.0.0","::1","fe80::1","2001:db8::192.0.2.1","1:2:3:4:5:6:7:8","::ffff:1.2.3.4","255.255.255.255"])
    s = list(base)
    for _ in range(rng.randint(1, 3)):
        op = rng.randint(0, 2); i = rng.randint(0, len(s))
        c = rng.choice(alphabet)
        if op == 0: s.insert(i, c)
        elif op == 1 and s: s.pop(min(i, len(s)-1))
        elif s: s[min(i, len(s)-1)] = c
    fuzz.append("".join(s))
which = sys.argv[1]
for c in (curated if which == "curated" else fuzz):
    print(c.encode("utf-8").hex())
