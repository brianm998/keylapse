#!/usr/bin/env python3
"""Compare two uncompressed BMPs: print differing byte count and the largest difference.

usage: python3 -I compare_pixels.py A.bmp B.bmp
"""
import sys

a = open(sys.argv[1], "rb").read()
b = open(sys.argv[2], "rb").read()
if len(a) != len(b):
    print("size-differs", len(a), len(b))
    sys.exit(0)
diff = [abs(x - y) for x, y in zip(a, b) if x != y]
print("differing-bytes", len(diff), "max-diff", max(diff) if diff else 0)
