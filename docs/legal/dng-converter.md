# Adobe DNG Converter licence summary

Delivers `LEGAL-1` (STARTUP.md, Milestone 2). It gates `ADOBE-3`.

**This is not legal advice.** It is a reading of the licence text by a software tool, written so the owner can decide. A lawyer should confirm it if the decision matters. Adobe can answer questions about its own terms.

## The text that was read

| Item | Value |
|---|---|
| Title | "ADOBE Software License Agreement" |
| Version or date inside the text | **None.** The text has no version number, revision date or product name. |
| Where obtained | Copied by the owner from the Adobe DNG Converter installer's licence step during installation, not from a web page. No URL. |
| Date obtained | 2026-12-27 |
| DNG Converter version it came with | Not recorded. The owner should add it here. |
| Length | 276 lines, 67,199 bytes |
| SHA-256 of the file read | `f8ecccc4ab044b75887d712d97e18d38cc9e08abcd75220f6be012b2cafe73c2` |

The licence text itself is not copied into this repository. The installed app contains no copy of it, so the owner's copy is the only source. Section numbers below are the text's own. Quotations are short and exact.

**Important:** this is Adobe's general agreement for all its software. It never mentions DNG Converter or any command-line option. Most of it covers other products (Acrobat, Flash, After Effects, fonts, online services) and does not apply.

## What the text says

### 1. Automated use from another program

- 4.2: "Customer agrees that it will not use the Software other than as permitted by this agreement and that it will not use the Software in a manner inconsistent with its design or Documentation."
- 2.1.7.2: the licence "does not permit Customer to install or access (either directly or through commands, data, or instructions) the Software: (a) from or to a Computer not part of Customer's Internal Network; (b) for enabling web hosted workgroups or web hosted services available to the public; ... (d) as a component of a system, workflow or service accessible by more than the Permitted Number of users; or (e) for operations not initiated by an individual user (e.g., automated server processing)."
  - This sits in 2.1.7 "Server Use", which is about installing the Software on a server.
- 2.2.3(d), for memberships: "Customer may not enable or allow others to use the Software as Customer."
- 4.7: "Customer will not use or offer the Software on a service bureau basis."
- 13: businesses can be audited to check their licences, no more than once every twelve months.
- Nothing says that starting the program from another program, or passing it command-line options, is allowed or forbidden.

### 2. Use of the output

- 1.7: "'Output File' means an output file Customer creates with the Software." The DNGs, and previews embedded in them, are Output Files.
- 2.1.2.1 and 2.1.2.2: output of non-serialized or evaluation software may be used "only for internal, non-commercial, and non-production purposes".
- 16.6.5: some fonts may not be included "within any Output Files". This is about fonts and is not relevant to DNG output.
- The text has no clause that claims ownership of Output Files or restricts what is done with them otherwise.
- 3: Adobe owns "the Software", and "Except as expressly stated herein, this agreement does not grant Customer any intellectual property rights in the Software". Output Files are not part of the Software as defined in 1.9.

### 3. Commercial use

- 2.1.1: the licence is "non-exclusive and limited" and is granted "Subject to Customer's continuous compliance with this Agreement and payment of the applicable license fees".
- 2.1.2.1: software "provided without a serial number" may be used "for demonstration, evaluation, and training purposes only", and its Output Files only for "internal, non-commercial, and non-production purposes".
- 1.5: "Customer" includes "any legal entity that obtained the Software and on whose behalf it is used; for example, and as applicable, your employer."
- 6(vi): "any software made available by Adobe for free via web download from an Adobe website" is "AS-IS and without warranty".
- No clause names a free download as commercial or non-commercial.

### 4. Redistribution or bundling

- 4.6.1: "CUSTOMER WILL NOT RENT, LEASE, SELL, SUBLICENSE, ASSIGN, OR TRANSFER ITS RIGHTS IN THE SOFTWARE ... OR AUTHORIZE ANY PORTION OF THE SOFTWARE TO BE COPIED ONTO ANOTHER INDIVIDUAL OR LEGAL ENTITY'S COMPUTER EXCEPT AS MAY BE EXPRESSLY PERMITTED HEREIN."
- 4.5: the Software "is designed and provided to Customer as a single product", and Customer "may not unbundle the component parts".
- 4.3 and 4.4: no modifying, porting, adapting, translating, reverse engineering or decompiling (4.4 has exceptions in 16.1).
- 2.3 (Content Files) and 2.4 (sample code) allow some redistribution, but only of those items.
- The text gives no permission to ship the program inside another product.

### 5. Use of the Adobe name

- 2.4: sample code may be distributed only if the Customer "does not use the Adobe name, logos, icons, or other Adobe trademarks to market its application". This is about sample code.
- Last paragraph: "Adobe" and other names "are either registered trademarks or trademarks of Adobe Systems Incorporated ... All other trademarks are the property of their respective owners."
- 16.4.2: "Adobe does not control, endorse, or accept responsibility for Third Party Online Services."
- No clause grants any right to use the Adobe name, logos or icons.

## Interpretation

These are readings, not facts in the text.

- **Starting DNG Converter from Keylapse after the user installs it and accepts the licence:** most plausibly this is the user using the Software on their own computer, started by their own action in Keylapse. The only clause that mentions automation, 2.1.7.2(e), is part of the server-use section and reads as about servers. A reading that applies it to a desktop is possible but not the natural one.
- **Previews as Output Files:** the text puts no limit on their use except in the non-serialized and evaluation cases of 2.1.2.1 and 2.1.2.2.
- **Bundling:** 4.6.1 reads as forbidding it. This document does not propose it. The existing rule stands: the user installs DNG Converter, and Keylapse only finds it and links to Adobe's download page.
- **Name:** use "Adobe DNG Converter" only to say which program is needed. No logos or icons, no wording that suggests endorsement. This matches AGENTS.md.

## What stays unclear

1. **Which licence class applies.** DNG Converter is free and has no serial number. 2.1.2.1 limits non-serialized software to "demonstration, evaluation, and training" and its output to "internal, non-commercial, and non-production purposes". Read literally, that would rule out use for real work. The text does not say whether a free download is "non-serialized Software" in this sense. This is the largest open point, and it matters for photographers who sell their work.
2. **Whether the text is the one that governs.** It has no product name or version. Adobe may publish separate terms for DNG Converter, or a different text in another version. Section 11 says this is the entire agreement for "the Software", which is not specific.
3. **Whether another program driving the app counts.** 4.2 forbids use "inconsistent with its design or Documentation". The command-line options are used in the technical guide, but this document did not check whether Adobe's DNG Converter documentation describes them. Treat that as **[UNTESTED]**.
4. **Whether 2.1.7.2(e) reaches desktops.** See the interpretation above.
5. **Commercial use of Keylapse itself.** Keylapse is a separate program. The text says nothing about a third-party program that calls Adobe software.
6. **Jurisdiction.** Section 10 sets governing law by where the licence was obtained. Consumer rights in 16.1 vary by country. Users in other places may be under other terms.
7. **Later changes.** Updates (1.9, 5) "may be licensed ... with additional or different terms". A new DNG Converter version may bring a new text. Every release should be checked again if the Adobe path stays.

## Evidence labels

- The quotations and section numbers: **[DOCUMENTED]**, from the file with the SHA-256 above, on 2026-12-27.
- Everything under "Interpretation": **[DESIGN]**. It has not been tested against Adobe's wording or confirmed by Adobe.
- Whether the DNG Converter command line is described in Adobe's documentation: **[UNTESTED]**.

## Owner's decision

**Status: pending**

Question for the owner: **Do you allow Keylapse to start Adobe DNG Converter, when the user has installed it themselves, to make previews, or do you want the Adobe preview path dropped?**

- **Allow:** `ADOBE-3` may start. Keylapse never bundles or ships DNG Converter. Section 1 of "What stays unclear" is accepted as a risk, or checked with Adobe or a lawyer first.
- **Drop:** the Adobe preview path is removed and RawTherapee remains the preview engine.

Decision: allow
Decided by: the owner. Keylapse never bundles DNG Converter; the user installs it.
Date: 2026-12-28
