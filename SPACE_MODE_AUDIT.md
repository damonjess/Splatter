# Splatter Space Mode — Phase 1 audit and architecture

Date: 2026-12-18

## 1. Audit of the existing repository

### Capture and ARCore
- `ScanScreen` + `MainActivity.ARCameraRenderer` own the live ARCore preview.
  The renderer calls `Session.update()`, draws the camera texture, reads tracked
  planes, tracking state, motion, brightness and depth coverage, and saves
  frames through `FrameSaver`.
- `ScanMode` has Object, Room Map, Photo Mesh, Photo SfM, Space from photos,
  Video and 360 Photo. Object, Room Map, Photo Mesh, Photo SfM and 360 are live
  capture modes. Space from photos and Video are gallery imports.
- `FrameSaver` stores, per saved frame: `rgb_<ts>.jpg`, `depth_<ts>.raw`
  (16-bit millimetres), `confidence_<ts>.raw`, `depthdims_<ts>.txt`,
  `pose_<ts>.txt` (ARCore OpenGL pose) and `intrinsics_<ts>.txt`.
- Capture currently saves every 100 ms while recording. There is no spatial
  keyframe selection, scan duration record, capture-type concept, live
  geometry accumulation, or live coverage map.
- `RoomPlaneCapture` snapshots ARCore floor, wall and ceiling planes every
  300 ms in Room mode into `arcore_planes.txt`.

### Poses, depth and coordinate system
- `CameraPose` converts ARCore camera poses (OpenGL, +Y up, -Z forward) into
  the pipeline frame (x right, y down, z forward) by flipping the Y and Z
  camera basis columns. `CameraPoseTest` covers this.
- World coordinates stay in ARCore's gravity-aligned world frame across the
  whole session. A multi-room space that is captured in one session therefore
  already shares one world frame and one scale.
- Depth is raw 16-bit millimetres. Intrinsics are camera-image pixels and are
  scaled to depth and bitmap resolutions.
- `DepthAvailability` samples depth files to decide whether depth is usable.
- Known limitation: real ARCore tracking/depth cannot be exercised in JVM
  tests. Pure geometry and state logic can be tested with synthetic data.

### Geometry and fusion
- `RoomReconstructionProcessor` only fits a few axis-aligned planes and writes
  a degenerate OBJ; it is not used for the Room Map mesh.
- `FrameProcessor` unprojects depth to a voxel-deduplicated coloured point
  cloud for splat modes.
- `DepthMeshFuser` is the reusable mesh core: unprojects depth grids with the
  pipeline pose, rejects depth jumps and long slivers, suppresses quads already
  covered by an earlier frame, shares vertices in a voxel hash, keeps only
  connected components with at least `minComponentTriangles`, compacts unused
  vertices and orients faces toward the camera.
- `PhotogrammetryProcessor` samples frames, masks low-confidence depth, applies
  a 3x3 median filter, picks an adaptive stride, fuses with `DepthMeshFuser`,
  smooths, computes normals and bakes photo colours. It has parameters for
  frame limits, voxel size, tolerance, smoothing and sharp colours.
- Gaps: no spatial/angular keyframe selection for large captures, no space
  specific cleanup (duplicate faces, large relative fragments), no floor /
  wall / ceiling classification from the mesh, no multi-room segmentation,
  no doorway detection, and no mesh layout metadata.
- `ModelCleanup` removes isolated point-cloud outliers and works on up to
  1.5 M points with a fast voxel path above 600 k points.

### Photo texture baking
- `MeshColorBaker` projects every vertex into every photo view. It checks
  view frustum, depth-based occlusion, front-facing normal, and weights the
  colour by facing angle and distance. `sharpColors` uses a tighter occlusion
  tolerance and stronger facing/distance weighting.
- Gaps: no per-view exposure or white-balance normalisation; per-vertex colour
  only (no UV texture atlas); OBJ export has vertex colours only (no MTL or
  image texture); GLB carries `COLOR_0` vertex colours, not a base-colour
  texture.

### Room plan and room shell
- `RoomPlanBuilder` measures a single room footprint from the captured 3D
  cloud when at least 300 points exist: height-band occupancy grid, closing,
  largest connected component, hole filling, convex hull, RDP simplification,
  outline walls, oriented extents. It falls back to raw ARCore floor planes.
- `RoomMeshBuilder` builds a closed shell (floor + walls, no ceiling) from a
  `RoomPlan`. `RoomSceneMeshBuilder` adds scanned photo geometry inside the
  room, removes ceiling triangles and dims the shell.
- Gaps: single convex footprint, no non-convex L-shapes, no room labels, no
  doorways/openings, no per-room area/volume, and the white shell covers
  openings if used for Space. Space must use the fused photo mesh directly so
  real doorways and windows stay open.

### Viewer
- `MeshView` + `GLMeshRenderer`: orbit, two-finger pan, pinch zoom, flick
  inertia, double-tap reset, turntable spin, wireframe, backgrounds, point
  cloud / LiDAR mode, headlight shading, bounding-box framing, dollhouse
  framing.
- `ViewerScreen`: Mesh viewer and splat viewer, info card, PLY / OBJ / GLB
  export and share.
- `RoomMapScreen`: 2D plan canvas with pan/zoom, 3D Room point cloud, LiDAR
  point cloud, measured area/size/ceiling/walls, SVG / GLB export.
- Gaps: no first-person walkthrough, no top-down/floor-level view shortcuts,
  no ceiling/surface visibility controls, no photo-colour vs plain mode, no
  in-viewer measurement tool (only bounding-box stats), no dedicated Space
  viewer.

### Export and storage
- `MeshExporter` writes binary PLY with vertex colours and normals, OBJ with
  vertex colours, and binary GLB with `POSITION`, `COLOR_0` and indices.
- `PlyExporter` handles point-cloud PLY and `.splat` files.
- `ScanRepository` lists scans from `Android/data/.../files/scans/`, reads
  `mode.txt`, `title.txt`, `note.txt`, `thumbnail.jpg`, and loads saved
  outputs. `ScanSession` tracks frame count, point count, mesh, splat, PLY,
  thumbnail, panorama and room plan paths.
- Gaps: no Space metadata (capture type, duration, rooms, coverage, depth
  confidence, total area/volume, reconstruction statistics), no saved Space
  layout file, no room-to-room/doorway data, no textured OBJ/MTL, and no Space
  branch when reopening a saved scan.

### Tests that exist
- Pose conversion and unprojection, depth availability, frame calibration,
  depth fusion / colour baking / mesh I/O / GLB, Room plan and scene builder,
  ModelCleanup, room plane generation, SfM math and end-to-end, panorama
  pipeline, scan quality, imports and capture context.
- Gaps for Space: live coverage tracker, surface classification, keyframe
  selection, exposure normalisation, multi-room segmentation, doorway
  detection, space layout persistence, measurement picking/math, walkthrough
  camera math, textured export, and Space metadata.

## 2. Reuse decisions
- Reuse `CameraPose`, `FrameSaver` files, `DepthFilters`, `DepthMeshFuser`,
  `MeshColorBaker`, `TriangleMesh`, `MeshIo`, `GlbWriter`, `MeshExporter`,
  `ModelCleanup`, `RoomPlan` / `RoomPlan.toSvg`, `RoomPlanExporter`, and
  `ScanRepository`.
- Extend existing viewer renderer and view with opt-in features so Object,
  Room Map, Photo Mesh, Photo SfM, 360 and existing saved captures keep their
  current behaviour.
- Keep the existing `PHOTOS` mode id and data. Rename its visible label to
  "Photos → 3D" so "Space" unambiguously means the new live AR Space mode.

## 3. Proposed architecture

### Models and capture types
- `ScanMode.SPACE` ("Space"): live ARCore depth capture, own pipeline and
  viewer. `isLiveCapture` stays true for it.
- `SpaceScanType`: `SPACE`, `ROOM`, `MULTI_ROOM`, `OUTDOOR`. Each has a
  `SpaceConfig` with depth range, voxel size, frame caps, triangle cap,
  segmentation behaviour and ceiling requirements.
- Select type before or during capture in the Space capture sheet. Type is
  saved in `space_config.txt` when capture starts.

### Live capture
- `SpaceLiveTracker` (pure Kotlin, unit tested): consumes throttled depth
  samples (valid depth, pose, intrinsics, measured floor/ceiling plane
  heights) on a background executor.
  - Unprojects samples and estimates local normals from depth neighbours.
  - Keeps a bounded voxel-averaged coloured cloud for the live overlay.
  - Maintains two 2D grids in world X/Z: an observed-surface footprint grid
    and a floor grid, plus per-band hits for floor, walls, ceiling and
    mid-height objects.
  - Morphologically segments rooms from observed floor cells, labels the
    camera's current room, and exposes coverage, surface indicators, depth
    confidence, floor area and frontier cells.
- `SpaceLiveOverlayView` (custom Android view) draws the live world points
  over the camera preview using ARCore's current view/projection matrices.
- `SpaceCaptureOverlay` (Compose) shows coverage mini-map (scanned cells,
  unscanned gaps/frontier, camera arrow, room labels), surface indicators,
  depth confidence bar, capture progress, duration and current section.
  Guidance appears as inline hints: low light, tracking lost, moving too
  fast, low depth, floor/wall/ceiling missing, unscanned gaps, turn around.
- `ScanQualityEvaluator` gets Space-specific guidance without changing its
  existing outputs for other modes.

### Reconstruction pipeline (`SpaceReconstructor`)
1. Load frames (`pose`, `depth`, `confidence`, `rgb`, `intrinsics`, dims).
2. Pick geometry keyframes by translation/rotation spacing and coverage,
   capped by config. Pick colour views by spacing, capped by config.
3. Mask low-confidence depth, median filter, adaptive stride, fuse with
   `DepthMeshFuser` (shared voxels, depth-continuity, coverage suppression,
   connected-component filter).
4. Clean the mesh (remove duplicate/degenerate faces and tiny components),
   smooth lightly, compute normals.
5. Estimate per-view exposure and colour gains from valid-depth pixels;
   bake with `MeshColorBaker` using gain-corrected, occlusion-tested,
   view-weighted multi-photo projection.
6. Classify floor, walls, ceiling and objects from normals and height bands.
7. Build the measured layout with `SpaceLayoutBuilder`:
   - floor mask and footprint mask on a 0.10 m grid,
   - non-convex boundary tracing + RDP simplification (keeps L-shapes),
   - room cores from eroded floor mask and multi-source flood-fill labels
     (splits rooms at doorways for Space / Multi-Room; one room for Room),
   - doorways from boundaries between room labels,
   - per-room floor area, width, depth, height, volume, outline and walls,
   - confidence grade based on depth, coverage and mesh density — never a
     claim of tape-measure accuracy.
   - Also emits a combined `RoomPlan` for the existing SVG exporter.
8. Persist:
   - `model_mesh.ply`, `model_mesh.obj` (+ `.mtl` + texture), `model_mesh.glb`
     (textured when an atlas is built), `space_texture.jpg`,
   - `space_meta.txt`, `space_layout.txt`, `space_config.txt`,
   - `room_plan.txt` + `room_plan.svg` for the combined plan,
   - `model.ply` / `model.splat` for the dense photo-coloured point cloud.
9. Record processing stats in the scan note. On reopen, load mesh, layout and
   metadata directly — no reconstruction.

### Texture atlas and exports (`SpaceTextureBaker`)
- Build a texture atlas from the baked, gain-corrected mesh by charting
  triangles into normal-coherent charts, packing charts into a 2048x2048
  atlas with padding, and rasterising each triangle by projecting its
  surface through the best available photo view (with depth occlusion).
- Fill empty padding around charts (dilation) so seams do not show black.
- Write:
  - JPEG atlas `space_texture.jpg`,
  - OBJ with `vt` coordinates and `usemtl` plus an MTL referencing the atlas,
  - GLB with `TEXCOORD_0`, embedded JPEG texture, sampler and material,
  - PLY with vertex colours as before.
- If the atlas fails, keep the vertex-colour OBJ/GLB fallback and say so.

### Space viewer (`SpaceViewerScreen`)
- Dedicated viewer for `ScanMode.SPACE`:
  - orbit / pan / pinch, spin, reset, wireframe, backgrounds,
  - first-person walkthrough: drag to look, on-screen forward/back/strafe
    buttons at 1.6 m eye height, floor-clamped to the space bounds,
  - view chips: Orbit, Walk, Top, Floor, Reset,
  - surface visibility: ceiling cutaway on/off, photo colours vs clay,
  - measurement mode: tap two points on the mesh; ray/screen pick returns 3D
    vertices, draws a line + markers in GL, shows the metric distance and a
    sensor-based confidence label; clear button,
  - plan tab / canvases: combined 2D plan with room labels and doorways,
    room-to-room stats, room list, area / volume / ceiling height / wall
    lengths, confidence, scan type, duration and reconstruction stats,
  - exports: Save / Share GLB, OBJ+MTL+texture bundle (ZIP), PLY, plan SVG.

### Persistence and repository
- `ScanSession` gains optional `spaceMeta` and `spaceLayoutPath` fields (or
  loaded on demand) with repository support for `space_meta.txt` and
  `space_layout.txt`.
- Gallery card shows "Space · N rooms · area · duration" and opens
  `SpaceViewerScreen`; the Space tile starts live capture; the old photo
  import tile says "Photos → 3D".

### Performance and reliability
- Live tracking is throttled (~4 Hz), runs off the GL thread, keeps bounded
  buffers, and never blocks preview or capture.
- Reconstruction runs on `Dispatchers.Default`; caps frames, triangles,
  keyframes and atlas size; frees bitmaps and raw buffers each frame.
- Graceful failures: missing depth → message + point-cloud fallback; no
  layout → viewer still opens with raw stats and no measured plan; atlas
  failure → vertex-colour export; tracking loss → inline hint and capture
  keeps waiting; no memory for huge scans → caps and existing OOM guards.

## 4. Implementation phases
1. Audit + design (this file), commit checkpoint.
2. Pure Kotlin Space core: scan types/config, live tracker, layout builder,
   metadata, keyframe selection, exposure gains, measurement math + tests.
3. Capture UX and reconstruction integration: Space mode, live overlay,
   `SpaceReconstructor`, texture atlas/exports, persistence, gallery routing.
4. Space viewer: walkthrough, views, ceiling/colour controls, measurement,
   plan tab, exports, stats, reopen.
5. Tests, edge-case hardening, full build, device smoke check where possible,
   commit checkpoints after each phase.

## 5. Honest limits
- No physical ARCore walkthrough is possible from this environment. Live
  capture, tracking quality and sensor accuracy need verification on the
  HONOR Magic 8 Pro by the user.
- Space measurements come from single-session ARCore depth; they are
  estimates and need on-site checking for critical work.
- The atlas texture is a baked projection of captured photos, not a
  full photogrammetry UV unwrap; sharpness is limited by mesh density, photo
  focus and atlas resolution.
