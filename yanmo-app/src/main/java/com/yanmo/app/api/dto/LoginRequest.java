package com.yanmo.app.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** 登录请求：单入口令。 */
public record LoginRequest(
        @NotBlank(message = "请输入口令")
        @Size(max = 128, message = "口令过长")
        String password
) {
}
