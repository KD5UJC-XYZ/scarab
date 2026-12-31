// SPDX-License-Identifier: Apache-2.0
//
// Counts the payments in the Byron blocks of an immutable chunk (standard input), and those whose
// transaction is not in the encoding the reference writes: a definite list of three; inputs and
// outputs of indefinite length; definite maps with ascending keys; every head in its shortest form,
// inside the tag-24 items too. With `-f`, reads one `[transaction, witnesses]` and tells which it is.
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef const uint8_t *P;

typedef struct {
  int major, info, minimal;
  uint64_t arg;
  P next;
} Head;

static P end;

static void die(const char *what) {
  fprintf(stderr, "scan: %s\n", what);
  exit(3);
}

static Head head(P p) {
  if (p >= end) die("the input ends early");
  Head h = {.major = *p >> 5, .info = *p & 31, .minimal = 1, .arg = 0};
  p++;
  if (h.info < 24) {
    h.arg = h.info;
  } else if (h.info <= 27) {
    int size = 1 << (h.info - 24);
    if (end - p < size) die("the input ends early");
    for (int i = 0; i < size; i++) h.arg = h.arg << 8 | p[i];
    p += size;
    uint64_t shorter = size == 1 ? 23 : size == 2 ? 0xff : size == 4 ? 0xffff : 0xffffffff;
    h.minimal = h.arg > shorter;
  } else if (h.info != 31) {
    die("not a head");
  }
  h.next = p;
  return h;
}

static P skip(P p) {
  Head h = head(p);
  p = h.next;
  if (h.info == 31) {
    if (h.major == 7) die("a break");
    while (head(p).info != 31 || *p != 0xff) p = skip(p);
    return p + 1;
  }
  uint64_t items = h.major == 4 ? h.arg : h.major == 5 ? 2 * h.arg : h.major == 6 ? 1 : 0;
  if (h.major == 2 || h.major == 3) {
    if (h.arg > (uint64_t)(end - p)) die("the input ends early");
    return p + h.arg;
  }
  while (items-- > 0) p = skip(p);
  return p;
}

// A definite head of `major`; `*canonical` is cleared if it is not in its shortest form.
static P take(P p, int major, uint64_t *arg, int *canonical) {
  Head h = head(p);
  if (h.major != major || h.info == 31) die("another shape");
  if (!h.minimal) *canonical = 0;
  *arg = h.arg;
  return h.next;
}

static P expect(P p, int major, uint64_t arg, int *canonical) {
  uint64_t actual;
  p = take(p, major, &actual, canonical);
  if (actual != arg) die("another shape");
  return p;
}

// `p` moved on by `count` bytes.
static P within(P p, uint64_t count) {
  if (count > (uint64_t)(end - p)) die("the input ends early");
  return p + count;
}

static P attributes(P p, int *canonical) {
  uint64_t count, value;
  int64_t last = -1;
  p = take(p, 5, &count, canonical);
  for (uint64_t i = 0; i < count; i++) {
    p = take(p, 0, &value, canonical);
    if ((int64_t)value <= last) *canonical = 0;
    last = (int64_t)value;
    p = take(p, 2, &value, canonical);
    p = within(p, value);
  }
  return p;
}

static P input(P p, int *canonical) {
  uint64_t value;
  p = expect(p, 4, 2, canonical);
  p = expect(p, 0, 0, canonical);
  p = expect(p, 6, 24, canonical);
  p = take(p, 2, &value, canonical);
  P last = within(p, value);
  p = expect(p, 4, 2, canonical);
  p = within(expect(p, 2, 32, canonical), 32);
  p = take(p, 0, &value, canonical);
  if (p != last) die("an input's length");
  return p;
}

static P output(P p, int *canonical) {
  uint64_t value;
  p = expect(p, 4, 2, canonical);
  p = expect(p, 4, 2, canonical);
  p = expect(p, 6, 24, canonical);
  p = take(p, 2, &value, canonical);
  P last = within(p, value);
  p = expect(p, 4, 3, canonical);
  p = within(expect(p, 2, 28, canonical), 28);
  p = attributes(p, canonical);
  p = take(p, 0, &value, canonical);
  if (p != last) die("an address's length");
  p = take(p, 0, &value, canonical);     // the checksum
  return take(p, 0, &value, canonical);  // the lovelace
}

static uint8_t peek(P p) {
  if (p >= end) die("the input ends early");
  return *p;
}

static P list(P p, P (*item)(P, int *), int *canonical) {
  if (peek(p) != 0x9f) {
    *canonical = 0;
    return skip(p);
  }
  for (p++; peek(p) != 0xff;) p = item(p, canonical);
  return p + 1;
}

static P transaction(P p, int *canonical) {
  p = expect(p, 4, 3, canonical);
  p = list(p, input, canonical);
  p = list(p, output, canonical);
  return attributes(p, canonical);
}

int main(int argc, char **argv) {
  if (argc != 2) die("one argument: the chunk's name, or -f");
  size_t size = 0, capacity = 1 << 26, count;
  uint8_t *bytes = malloc(capacity);
  while (bytes && (count = fread(bytes + size, 1, capacity - size, stdin)) > 0) {
    size += count;
    if (size == capacity) bytes = realloc(bytes, capacity *= 2);
  }
  if (!bytes) die("no memory");
  if (ferror(stdin)) die("the input cannot be read");
  if (size == 0) die("no input");
  end = bytes + size;
  int ignored;
  if (strcmp(argv[1], "-f") == 0) {
    int canonical = 1;
    if (skip(transaction(expect(bytes, 4, 2, &ignored), &canonical)) != end) die("bytes after it");
    puts(canonical ? "canonical" : "not canonical");
    return 0;
  }
  long blocks = 0, boundaries = 0, later = 0, payments = 0, others = 0;
  for (P p = bytes; p < end; p = skip(p)) {
    uint64_t era;
    p = take(expect(p, 4, 2, &ignored), 0, &era, &ignored);
    if (era != 1) {
      if (era == 0) boundaries++;
      else later++;
      continue;
    }
    blocks++;
    P q = skip(expect(p, 4, 3, &ignored));  // past the header
    q = expect(q, 4, 4, &ignored);
    if (peek(q) != 0x9f) die("the payments of a block");
    for (q++; peek(q) != 0xff; q = skip(q)) {
      int canonical = 1;
      q = transaction(expect(q, 4, 2, &ignored), &canonical);
      payments++;
      if (!canonical) others++;
    }
  }
  printf("%s blocks %ld boundaries %ld later %ld payments %ld notcanonical %ld\n", argv[1], blocks,
         boundaries, later, payments, others);
  return 0;
}
