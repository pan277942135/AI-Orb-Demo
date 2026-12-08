# Six-frame captures

No GPU/device capture was possible in this environment, so KF01..KF06.png are intentionally
absent. They are never synthesized from the reference image. To produce them, run the app on the
HUAWEI CMS-AL20, capture the Animation Viewport at 0/320/960/1760/2560/3200 ms, save as
`KF01.png`..`KF06.png` in this directory and run:

```bash
python3 tools/tab3_transition/kf01_kf06_visual_acceptance.py \
  --frames workspace/deliveries/P0-03-V1.2/visual \
  --output workspace/deliveries/P0-03-V1.2/visual
```
