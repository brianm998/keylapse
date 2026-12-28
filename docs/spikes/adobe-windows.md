# Spike: can DNG Converter and Photoshop be driven on Windows?

Delivers STARTUP.md Milestone 2 Windows spike criterion and Approach > Platforms.

## Status: NOT RUN

No project machine runs Windows, so no measurement exists. Every Windows Adobe claim is [UNTESTED] and no label in STARTUP.md was changed. The spike's question stays open until the owner runs the script.

| Program | Windows status | Offered on Windows |
|---|---|---|
| Adobe DNG Converter | unproven | No |
| Photoshop (COM) | unproven | No |

The default lives in `AdobeSupport` (engine-api); `AdobeSupportTest` confirms both programs are not offered on Windows or Linux. To mark one proven, record evidence below, then add it to the table in `AdobeSupport` in the same change.

## What is needed

- A Windows x86_64 computer or virtual machine, PowerShell 5.1 or 7, Python 3 (for the XMP writer).
- Adobe DNG Converter installed; for the Photoshop part, a licensed Photoshop (it opens on screen). Do not install Adobe software on CI runners.
- One raw file. Keep it and the scratch folder outside the repository.

## How to run

```
scripts\spikes\windows\adobe-windows.ps1 -RawFolder D:\raws -RawName NAME.ARW -Scratch D:\spike [-Photoshop]
```

It writes `SCRATCH\report.txt` with versions, exit codes, output sizes, hashes and TIFF bit depth. It records no photo metadata. Paste the report below.

## Questions and results

| Question | Result |
|---|---|
| Does DNG Converter honour XMP sidecars? | [UNTESTED] |
| Exit code and output on failure (missing and corrupt input) | [UNTESTED] |
| Command-length limit (STARTUP.md assumes about 32,000 characters) | [UNTESTED] |
| Does Photoshop through COM (`Photoshop.Application`, `DoJavaScriptFile`) give 16-bit TIFFs that follow the XMP? | [UNTESTED] |

## Report

None yet. Record the Windows build, DNG Converter version and Photoshop version with it.
