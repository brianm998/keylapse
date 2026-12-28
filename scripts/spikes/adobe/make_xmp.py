#!/usr/bin/env python3
"""Write one XMP sidecar for the ADOBE-1 spike.

usage: make_xmp.py OUT.xmp EXPOSURE_TEXT PROCESS_VERSION BOM(yes|no) [CRS_VERSION]
EXPOSURE_TEXT is written as given, e.g. +0.503, so decimals are not rounded here.
"""
import sys

out, exposure, pv, bom = sys.argv[1:5]
crs_version = sys.argv[5] if len(sys.argv) > 5 else "15.4"
begin = "﻿" if bom == "yes" else ""
text = f'''<?xpacket begin="{begin}" id="W5M0MpCehiHzreSzNTczkc9d"?>
<x:xmpmeta xmlns:x="adobe:ns:meta/">
 <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
  <rdf:Description rdf:about=""
    xmlns:crs="http://ns.adobe.com/camera-raw-settings/1.0/"
    crs:Version="{crs_version}"
    crs:ProcessVersion="{pv}"
    crs:WhiteBalance="As Shot"
    crs:Exposure2012="{exposure}"
    crs:ToneCurveName2012="Linear"
    crs:HasSettings="True"
    crs:AlreadyApplied="False"/>
 </rdf:RDF>
</x:xmpmeta>
<?xpacket end="w"?>
'''
with open(out, "w", encoding="utf-8", newline="\n") as f:
    f.write(text)
