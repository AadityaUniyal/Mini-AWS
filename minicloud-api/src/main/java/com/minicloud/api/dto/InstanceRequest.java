package com.minicloud.api.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class InstanceRequest {
    @NotBlank
    private String name;
    private String type;    // MICRO, SMALL, MEDIUM
    private String command; // command to execute as the "instance"
    private String securityGroupId; 

    /** A port the instance listens on; Docker publishes it on 127.0.0.1. */
    @Min(1)
    @Max(65535)
    private Integer port;
}
