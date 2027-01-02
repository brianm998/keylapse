# Adobe developer terms and the Lightroom plug-in

Keylapse makes finals with Lightroom Classic through a small plug-in of its own. Adobe has terms for such plug-ins. This summary is for the owner, who must decide before a public release.

**This is not legal advice.** It is a reading by a software tool. A lawyer, or Adobe, should confirm it if the decision matters.

## The text that was read

| Item | Value |
|---|---|
| Title | "Adobe Developer Terms of Use", last updated June 18, 2024 |
| Source | <https://wwwimages2.adobe.com/content/dam/cc/en/legal/servicetou/Developer-Terms-en_US-20240618.pdf>, 16 pages |
| Read on | 2027-01-01 |
| SHA-256 | `acfa1ab173c25eb490c531c144ff0c2c5a62ca578a00c788162069b82add13a7` |

- It is the newest version a web search found. A newer one may exist.
- It never names Lightroom. It covers the SDK files, plug-in interfaces and documentation that Adobe provides ("Developer Tools"), and any plug-in made to work with Adobe software ("Developer Software") (1.1, 2.22, 2.23).
- The Lightroom SDK folders 8.0 and 12.1 contain no licence file. Their sample code refers to a licence agreement that came with it; that text was not found.
- The terms for Lightroom Classic itself, as an app the user subscribes to, were **not** read.

## What Keylapse ships

- Four Lua files of our own. No SDK file, sample code, documentation, icon or catalog from Adobe.
- The plug-in calls functions that are built into the user's own Lightroom. It is installed for one export and removed afterwards.
- Keylapse is licensed under the GNU GPL, version 3.

## What the terms say

| Section | In short | For Keylapse |
|---|---|---|
| 4.1(A) | The SDK may be used to develop and test plug-ins. Shipping parts of it needs Adobe's approval | We ship no part of it |
| 5.1, 5.2 | Adobe may restrict plug-ins it has not approved, may withdraw approval, and may require its own channels | **Open.** Keylapse would be published on GitHub without approval |
| 6.1 | No reverse engineering of Adobe software | **Open.** Keylapse copies the structure of the user's catalog into an empty one. The catalog format is not part of the SDK |
| 6.2 | A plug-in must not interfere with how Adobe software works or looks | **Open.** Keylapse starts and quits Lightroom and switches its catalog, at the user's request |
| 6.6 | SDK material must not be combined with software such that it falls under an open-source licence | We ship none of it. Whether calling Lightroom's functions from GPL code counts is not stated |
| 6.15 | The plug-in must have its own user licence that does not contradict these terms | Ours is the GPL. Whether that is enough is not stated |
| 6.16 | Output of Adobe software must not be used to train or improve machine-learning systems | Keylapse does not. Users may need to know |
| 6.17 | No use in mainland China, Russia and other restricted countries without permission | **Open.** A public download cannot prevent it |
| 8.1, 8.2(D) | Adobe's names may be used to say what an approved plug-in works with, but not in its name or icon | The plug-in is called "Keylapse export". We use no icons or logos |
| 11.2 | The developer covers Adobe's losses from claims about the plug-in | The owner takes this on |
| 14.2, 14.3 | Adobe may end these rights at any time; distribution must then stop | Lightroom is optional, so it can be removed without harming the rest |

## Reading [DESIGN]

- Nothing in the text plainly forbids the plug-in. Third-party Lightroom plug-ins are common, but that is no proof that the terms allow ours.
- The approval right (5.1) and the catalog (6.1) are the largest open points. Adobe can be asked about both.
- Using it privately on the owner's own Mac raises fewer questions than publishing it, because the approval and distribution sections are about distributing.

## Owner's decision

**Status: pending.** May a public release of Keylapse include Lightroom Classic finals?

- **Include:** the open points above are accepted as a risk, or cleared with Adobe or a lawyer first.
- **Leave out:** the release does not offer Lightroom. Photoshop, DNG Converter and RawTherapee are not affected.
