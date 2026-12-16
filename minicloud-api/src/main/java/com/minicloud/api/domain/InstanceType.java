package com.minicloud.api.domain;

/** Instance sizes with their AWS vCPU and memory figures; the Docker runtime applies them as limits. */
public enum InstanceType {
    T2_MICRO(0.0116, 1, 1024),
    T2_SMALL(0.023, 1, 2048),
    T2_MEDIUM(0.046, 2, 4096),
    T3_LARGE(0.096, 2, 8192),
    M5_XLARGE(0.192, 4, 16384);

    private final double costPerHour;
    private final int vcpus;
    private final int memoryMb;

    InstanceType(double costPerHour, int vcpus, int memoryMb) {
        this.costPerHour = costPerHour;
        this.vcpus = vcpus;
        this.memoryMb = memoryMb;
    }

    public double getCostPerHour() {
        return costPerHour;
    }

    public int getVcpus() {
        return vcpus;
    }

    public int getMemoryMb() {
        return memoryMb;
    }
}
