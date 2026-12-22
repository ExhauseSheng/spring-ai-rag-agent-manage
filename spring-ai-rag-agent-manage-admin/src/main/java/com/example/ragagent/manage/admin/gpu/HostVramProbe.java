package com.example.ragagent.manage.admin.gpu;

/**
 * 宿主显卡空闲显存探测（P1.2-S41）。返回 null = 探测失败/无卡（未知即拒绝，不做乐观假设）。
 */
public interface HostVramProbe {

    /** 空闲显存（MiB），单位与 nvidia-smi 一致。 */
    Integer freeMib();
}