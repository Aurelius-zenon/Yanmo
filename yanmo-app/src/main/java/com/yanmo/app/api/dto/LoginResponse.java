package com.yanmo.app.api.dto;

/**
 * 登录响应。
 *
 * @param token     JWT（前端存 sessionStorage，随 Authorization 头回传）
 * @param expiresIn 有效期（秒）
 */
public record LoginResponse(String token, long expiresIn) {
}
