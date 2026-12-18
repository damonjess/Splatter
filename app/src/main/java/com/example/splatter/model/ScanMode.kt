package com.example.splatter.model

import com.example.splatter.processor.space.SpaceLimits

enum class ScanMode(
    val id: String,
    val displayName: String,
    val minDepthMeters: Float,
    val maxDepthMeters: Float,
    val voxelSizeMeters: Float,
    val maxPointLimit: Int,
    val enablePlaneDetection: Boolean,
    val detailLevelText: String,
    val scanDurationText: String,
    val description: String
) {
    OBJECT(
        id = "OBJECT",
        displayName = "Object",
        minDepthMeters = 0.3f,
        maxDepthMeters = 2.5f,
        voxelSizeMeters = 0.005f, // 5 mm voxel size
        maxPointLimit = 350_000,
        enablePlaneDetection = false,
        detailLevelText = "4–6 mm voxel (high detail)",
        scanDurationText = "Shorter scan duration",
        description = "0.3–2.5 m depth • 5 mm voxel size • Higher detail • Shorter scan"
    ),
    ROOM(
        id = "ROOM",
        displayName = "Room Map",
        minDepthMeters = 0.5f,
        maxDepthMeters = 5.0f,
        voxelSizeMeters = 0.015f, // 15 mm voxel size
        maxPointLimit = 1_200_000,
        enablePlaneDetection = true,
        detailLevelText = "Photo-textured 3D room + LiDAR point cloud",
        scanDurationText = "Walk slowly around the whole room",
        description = "Walk slowly and point at every surface and object. Splatter builds a photo-textured 3D dollhouse, a LiDAR-style point-cloud view, and a measured floor plan with area and ceiling height."
    ),
    /**
     * Dedicated live Space Mode (Polycam-style): ARCore Depth fusion of whole
     * rooms, multiple rooms and outdoor areas into one textured 3D space.
     */
    SPACE(
        id = "SPACE",
        displayName = "Space",
        minDepthMeters = 0.3f,
        maxDepthMeters = 7.0f,
        voxelSizeMeters = 0.014f,
        maxPointLimit = SpaceLimits.MAX_TRIANGLES,
        enablePlaneDetection = true,
        detailLevelText = "Live textured 3D space • floors, walls, ceilings, rooms",
        scanDurationText = "Walk slowly and sweep walls, floor and ceiling",
        description = "Live Space scan: ARCore Depth builds one coherent, photo-textured 3D environment you can walk through. Choose Space, Room, Multi-Room or Outdoor. Includes measured rooms, doorways and exports."
    ),
    PHOTO(
        id = "PHOTO",
        displayName = "Photo Mesh",
        minDepthMeters = 0.3f,
        maxDepthMeters = 5.0f,
        voxelSizeMeters = 0.005f, // Restored to 5mm to prevent degenerate triangle shredding
        maxPointLimit = 2_000_000, // triangle cap for the fused mesh
        enablePlaneDetection = false,
        detailLevelText = "Textured triangle mesh (photogrammetry-style)",
        scanDurationText = "Orbit slowly for full coverage",
        description = "0.3–5.0 m depth • 5 mm fusion voxel • Textured photo mesh • PLY + OBJ + GLB export"
    ),
    PHOTO_SFM(
        id = "PHOTO_SFM",
        displayName = "Photo SfM",
        minDepthMeters = 0.5f,
        maxDepthMeters = 8.0f,
        // Coarser than PHOTO: dense depth comes from plane-sweep stereo over
        // keyframes, so per-frame depth precision is ~cm-level at 2 m.
        voxelSizeMeters = 0.012f,
        maxPointLimit = 1_500_000,
        enablePlaneDetection = false,
        detailLevelText = "Photo-only SfM + plane-sweep mesh (no depth sensor)",
        scanDurationText = "Orbit slowly, keep overlap between views",
        description = "0.5–8.0 m depth • 12 mm fusion voxel • Works where depth fails (shiny/thin/dark) • PLY + OBJ + GLB export"
    ),

    /**
     * Polycam Space-style photo space scan: overlapping photos of one room,
     * reconstructed into a photo-textured 3D mesh with photo-only SfM.
     * No floor plan or metric measurements (gallery photos have no depth).
     */
    PHOTOS(
        id = "PHOTOS",
        displayName = "Photos → 3D",
        minDepthMeters = 0.3f,
        maxDepthMeters = 10.0f,
        voxelSizeMeters = 0.012f,
        maxPointLimit = 1_500_000,
        enablePlaneDetection = false,
        detailLevelText = "Photo-textured 3D space from 20–60 overlapping photos",
        scanDurationText = "Gallery import",
        description = "Photos → 3D: pick 20–60 sharp photos of one room. Splatter solves the camera path, builds a photo-textured 3D mesh and estimates scale, all on device."
    ),

    /** A video picked from the gallery, sampled into frames and reconstructed with SfM. */
    VIDEO(
        id = "VIDEO",
        displayName = "Video → 3D",
        minDepthMeters = 0.3f,
        maxDepthMeters = 10.0f,
        voxelSizeMeters = 0.012f,
        maxPointLimit = 1_500_000,
        enablePlaneDetection = false,
        detailLevelText = "Textured 3D from a slow orbit video",
        scanDurationText = "Gallery import",
        description = "Pick a slow, steady video around an object. Splatter keeps up to 60 sharp frames, solves their cameras and builds a textured 3D model."
    ),

    /**
     * 360° panorama: stand in one spot, sweep the phone around, and the frames are
     * stitched into a single equirectangular JPEG (with the GPano + GPS metadata
     * Google Maps needs). Nothing here is voxelised or meshed — the scan produces
     * one flat 2:1 image, so the geometry fields only exist to satisfy the enum.
     */
    PANORAMA(
        id = "PANORAMA",
        displayName = "360 Photo",
        minDepthMeters = 0.3f,
        maxDepthMeters = 5.0f,
        voxelSizeMeters = 0.02f,
        maxPointLimit = 0,
        enablePlaneDetection = false,
        detailLevelText = "4096 × 2048 equirectangular JPEG",
        scanDurationText = "Stand in one spot, sweep slowly all the way around",
        description = "One spot • full sphere • stitched to an equirectangular 360 JPEG with Google Maps metadata"
    );

    /** Modes that run on a live ARCore camera preview in the Scan screen. */
    val isLiveCapture: Boolean
        get() = this != PHOTOS && this != VIDEO

    companion object {
        /** Order shown in the live scan-mode picker. */
        val liveModes: List<ScanMode> = listOf(SPACE, OBJECT, ROOM, PHOTO, PHOTO_SFM, PANORAMA)

        fun fromId(id: String?): ScanMode {
            return entries.find { it.id.equals(id, ignoreCase = true) } ?: OBJECT
        }
    }
}
