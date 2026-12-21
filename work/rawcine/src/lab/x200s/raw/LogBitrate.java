package lab.x200s.raw;

/** A fixed choice is a target in decimal Mbit/s, never a promise of CBR. */
enum LogBitrate {
    AUTO(0), M100(100), M150(150), M200(200);

    final int mbps;
    LogBitrate(int mbps){this.mbps=mbps;}

    static LogBitrate stored(int mbps){
        for(LogBitrate r:values())if(r.mbps==mbps)return r;
        return AUTO;
    }

    int target(int width,int height,int fps){
        if(this!=AUTO)return mbps*1_000_000;
        // Preserve the original pixel-rate based target for auto, tests and export.
        return (int)Math.min(120_000_000,width*(double)height*fps*.24);
    }

    /** Return zero to skip unsupported manual rates without silently changing preset. */
    int resolve(int width,int height,int fps,int low,int high){
        int bps=target(width,height,fps);
        if(this!=AUTO&&(bps<low||bps>high))return 0;
        return Math.max(low,Math.min(bps,high));
    }

    int uhdTarget(int fps){return target(3840,2160,fps);}
    long bytesPerFrame(int fps){return (uhdTarget(fps)+8L*fps-1)/(8L*fps);}
    // Ten-minute test, with headroom for bitrate excursions and MP4 overhead.
    long testBytes(int fps){return Math.max(6_200_000_000L,uhdTarget(fps)*660L/8);}
}
