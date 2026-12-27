"""Roughness maps for the ground textures, derived from their colour + normal maps (no source maps ship with them)."""
import cv2, numpy as np, glob, os
D='/home/claude/desk-racer-vibing-in-break/asset-pack/textures/surfaces/'
# base roughness, weight of darkness (grain, joints = rougher), weight of normal-map relief, polish by broad wear
M=dict(wood_walnut=(.46,.55,.9),wood_oak_light=(.50,.50,.9),road_asphalt=(.80,-.35,.5),desk_mat_dark=(.78,.10,.4),cardboard_kraft=(.88,.10,.2),marble_white=(.20,.45,.8),
 cutting_board=(.60,.40,.8),paper_ruled=(.90,.05,.2),paper_paint=(.86,-.0,.2),tiles_bath=(.16,.9,1.6),chessboard=(.34,.18,.8),rug_playroom=(.95,.0,.1))
for k,(b,d,r) in M.items():
    im=cv2.imread(D+k+'.jpg'); n=cv2.imread(D+k+'_n.jpg'); im=cv2.resize(im,(512,512),interpolation=cv2.INTER_AREA); n=cv2.resize(n,(512,512),interpolation=cv2.INTER_AREA)
    g=cv2.cvtColor(im,cv2.COLOR_BGR2GRAY).astype(np.float32)/255; loc=g-cv2.blur(g,(61,61),borderType=cv2.BORDER_REFLECT)
    rel=1-n[...,0].astype(np.float32)/255; rel=rel-rel.min()
    x=b-d*loc+r*np.clip(rel,0,.4)
    if k=='paper_paint': # wet-look paint splats: saturated = glossy
        s=cv2.cvtColor(im,cv2.COLOR_BGR2HSV)[...,1].astype(np.float32)/255; x=x-np.clip(s-.25,0,.5)*1.1
    x=cv2.GaussianBlur(x,(0,0),.7); cv2.imwrite(D+k+'_r.jpg',(np.clip(x,.06,1)*255).astype(np.uint8),[cv2.IMWRITE_JPEG_QUALITY,82]); print(k,round(float(x.mean()),2),os.path.getsize(D+k+'_r.jpg')//1024,'KB')
