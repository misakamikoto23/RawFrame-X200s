package lab.x200s.raw;

/** Linear Rec.709 D65 to each working gamut and back, row-major.
 * Matrices derived from the published xy primaries with equal D65 white.
 * The sensor CCM is a device approximation. This is not a sensor calibration.
 * Profile choice does not change sensor gain or the user's chosen ISO. */
enum LogProfile {
    SLOG3("S-Log3","S-Gamut3.Cine",420,598,
        new double[]{.6456794776,.2591145470,.0952059754,.0875299915,.7596995626,.1527704459,.0369574199,.1292809048,.8337616753},
        new double[]{1.6269474097,-.5401385389,-.0868088709,-.1785155271,1.4179409275,-.2394254003,-.0444361150,-.1959199662,1.2403560812}),
    SLOG2("S-Log2","S-Gamut",347,582,
        new double[]{.5660490800,.3427630874,.0911878326,.0769613789,.7990545001,.1239841211,.0223509133,.1086120512,.8690370356},
        new double[]{1.8779151284,-.7941687613,-.0837463671,-.1768069813,1.3509996209,-.1741926396,-.0262011264,-.1484222623,1.1746233888}),
    VLOG("V-Log","V-Gamut",433,602,
        new double[]{.5851961465,.3226416225,.0921622310,.0785885674,.8196271147,.1017843179,.0227942379,.1142170237,.8629887384},
        new double[]{1.8065758837,-.6956972741,-.1108786096,-.1700903431,1.3059552161,-.1358648730,-.0252057840,-.1544683294,1.1796741134}),
    LOGC3("LogC3","ARRI Wide Gamut 3",400,572,
        new double[]{.6313210225,.2708007273,.0978782502,.0368199337,.7930369660,.1701431002,.0173697319,.1487891849,.8338410832},
        new double[]{1.6175234363,-.5372866222,-.0802368141,-.0705727409,1.3346130623,-.2640403214,-.0211017280,-.2269538752,1.2480556033}),
    // Appended to preserve the indices of existing camera preferences.
    RFLOG("RF-Log","BT.2020",401,659,
        new double[]{.627403895935,.329283038378,.043313065687,.069097289358,.919540395075,.011362315566,.016391438875,.088013307877,.895595253248},
        new double[]{1.660491002108,-.587641138789,-.072849863320,-.124550474522,1.132899897126,-.008349422604,-.018150763355,-.100578898008,1.118729661363});

    final String label,gamut;
    final double[] matrix,inverseMatrix;
    final int gray,white;
    LogProfile(String label,String gamut,int gray,int white,double[] matrix,double[] inverseMatrix){
        this.label=label;this.gamut=gamut;this.gray=gray;this.white=white;
        this.matrix=matrix;this.inverseMatrix=inverseMatrix;
    }
    int grayPct(){return Math.round(gray*100f/1023f);}
    int whitePct(){return Math.round(white*100f/1023f);}
    String description(){return label+"   ·   "+(this==LOGC3?"AWG3   EI 800":this==RFLOG?"BT.2020   v1":gamut);}
    double decode(double code10){
        double y=code10/1023.;
        switch(this){
            case RFLOG:
                // RF-Log v1. A tangent below black keeps small negative
                // channel values from the camera transform reversible.
                return code10<64?(code10-64)*.03*Math.log(2)/120
                        :.03*Math.expm1((code10-64)*Math.log(2)/120);
            case SLOG2:
                double t=(code10-64)/876.;
                return .9*219/155*(t<.030001222851889303?(t-.030001222851889303)/5:
                        Math.pow(10,(t-.646596)/.432699)-.037584);
            case VLOG:
                return y<.181?(y-.125)/5.6:Math.pow(10,(y-.598206)/.241514)-.00873;
            case LOGC3:
                return y<=.149658?(y-.092809)/5.367655:
                    (Math.pow(10,(y-.385537)/.247190)-.052272)/5.555556;
            default:
                return code10<171.2102946929?(code10-95)*.01125/76.2102946929:
                    .19*Math.pow(10,(code10-420)/261.5)-.01;
        }
    }
}
