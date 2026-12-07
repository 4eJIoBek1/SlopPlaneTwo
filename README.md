# Far(Slop)PlaneTwo
[![Build Status](https://jenkins.daporkchop.net/job/PorkStudios/job/FarPlaneTwo/job/master/badge/icon)](https://jenkins.daporkchop.net/job/PorkStudios/job/FarPlaneTwo/)
![GitHub code size in bytes](https://img.shields.io/github/languages/code-size/PorkStudios/FarPlaneTwo)
![Lines of code](https://img.shields.io/tokei/lines/github/PorkStudios/FarPlaneTwo)
[![Discord](https://img.shields.io/discord/428813657816956929?color=7289DA&label=discord)](https://discord.gg/FrBHHCk)
[![Patreon badge](https://img.shields.io/badge/dynamic/json?color=e64413&label=patreon&query=data.attributes.patron_count&suffix=%20patrons&url=https%3A%2F%2Fwww.patreon.com%2Fapi%2Fcampaigns%2F727078)](https://www.patreon.com/DaPorkchop_)

<img width="1920" height="1009" alt="2026-12-07_18 14 37" src="https://github.com/user-attachments/assets/7092f26c-3153-4836-ac2d-2ac0a7676910" />
<img width="1920" height="1009" alt="2026-12-07_18 34 32" src="https://github.com/user-attachments/assets/4fcd0634-5cc9-4a90-8b9d-0817b74bce26" />


WIP, though vanilla 1.12.2 seems like works fine now

This is a Minecraft mod which implements a Level-of-Detail (LoD) terrain renderer into the game.
The name is in reference to [Foghrye4's CWGFarPlaneView](https://www.curseforge.com/minecraft/mc-mods/cwg-far-plane-view), which is an addon for CubicWorldGen (which, in turn, is an addon for Cubic Chunks) which renders a plane at sea level with block and biome colors, and served as the original inspiration for me to make this.
**This mod is a work in progress! If you do decide to download this, don't expect stuff to work correctly because it probably won't.**

**Remember to [Read the FAQ first](https://github.com/PorkStudios/FarPlaneTwo/wiki/FAQ)**!

## Supported Versions & Mod Compatibility

- **Minecraft 1.12.2 — Forge** *(Cleanroom also works — tested on Cleanroom 0.7.16-alpha / Java 25 + LWJGL 3; MixinBooter is already built into Cleanroom)*
  - **Supported Mod APIs / Integrations:** Minecraft Forge, Cleanroom, MixinBooter, Cubic Chunks, Cubic World Gen, OptiFine, Biomes O' Plenty, IndustrialCraft 2, Valkyrien Skies 1, Chocolate Quest Repoured, Recurrent Complex, Alfheim
  - **Tested Mods:**
    - [OptiFine](https://optifine.net/) (`1.12.2_HD_U_G5`, including shader packs)
    - [Cubic Chunks](https://github.com/OpenCubicChunks/CubicChunks)
    - [Cubic World Gen](https://github.com/OpenCubicChunks/CubicWorldGen)
    - [Biomes O' Plenty](https://www.curseforge.com/minecraft/mc-mods/biomes-o-plenty) (`1.12.2-7.0.1.2445`, Overworld `BIOMESOP` rough generator + biome/boss fog compat)
    - [Chocolate Quest Repoured](https://www.curseforge.com/minecraft/mc-mods/cqrepoured) (`1.12.2-2.8.0B`, rough dungeon prediction in Overworld/BOP + Abyss Walker King boss fog compat; occasional false-positive or missing rough structures may occur where exact generation is affected by caves/ravines/other mods)
    - [Recurrent Complex](https://www.curseforge.com/minecraft/mc-mods/reccomplex) (`1.4.8.7`, rough structure, maze, and custom tree prediction + `TransformerRuins` decay; occasional false-positive or missing rough structures may occur due to live chunk order, caves/lakes, or overlapping structures from other mods)
    - [Alfheim](https://www.curseforge.com/minecraft/mc-mods/alfheim-lighting-engine) (`1.6`, Nether chunk lighting compatibility)
    - [IndustrialCraft 2](https://www.curseforge.com/minecraft/mc-mods/industrial-craft) (`2.8.221-ex112`, `ic2:te` TileEntity LOD state resolution, all cable/pipe variants, CF foam/walls)
    - [Valkyrien Skies 1](https://github.com/ValkyrienSkies) (`valkyrienskies 1.1.7`, `vs_world 1.0.0`, `vs_control 1.1.1` — shipyard chunk isolation, biome array NPE fix, translucent/stencil render ordering, LOD visibility filtering for non-cube/TESR blocks)

## Installation
*This is a Forge mod for Minecraft 1.12.2. Other versions WILL be supported in the future.*
1) Install [Minecraft Forge](https://files.minecraftforge.net/net/minecraftforge/forge/index_1.12.2.html) for Minecraft 1.12.2.
2) Download the mod from [Releases](https://github.com/4eJIoBek1/SlopPlaneTwo/releases).
3) Download dependency:
   - [MixinBooter](https://www.curseforge.com/minecraft/mc-mods/mixinbooter) (RocksDB is already bundled inside FP2).

For best results use cubic chunks and cubic world gen and set the world type to custom cubic.

(Cubic Chunks bundles Mixin inside it, so don't use both cubic chunks and mixin together.)
   - [Cubic Chunks](https://jenkins.daporkchop.net/job/OpenCubicChunks/job/CubicChunks/)
   - [Cubic World Gen](https://jenkins.daporkchop.net/job/OpenCubicChunks/job/CubicWorldGen/)

Some of the above pages should look a lot like this:

![download1](https://user-images.githubusercontent.com/25571687/119328744-49aa7e00-bc39-11eb-827f-f44611c8ae4e.png)

There can be a lot of links on these pages. Click on the first one underneath "Last Successful Artifacts".


## Goals and Motivations

My end goal is to achieve the following:

- be able to use render distances of *at least* 100 thousand blocks
- cause at most a 25% decrease in performance when using my i5-2520M's integrated graphics
- be compatible with [Cubic Chunks](https://github.com/OpenCubicChunks/CubicChunks)
- be as compatible as reasonably possible with other mods

I have exactly zero concern with doing stuff that is unsafe: for instance, [the client-side render tree](https://github.com/PorkStudios/FarPlaneTwo/blob/master/src/main/java/net/daporkchop/fp2/mode/common/client/FarRenderTree.java), which the renderer traverses when deciding which tiles to render each frame, is implemented entirely using off-heap memory.

At some point (once the internals of the mod are more polished) I'll probably write up a big section here describing exactly how a lot of the stuff works.
