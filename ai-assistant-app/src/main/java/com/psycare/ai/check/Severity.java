package com.psycare.ai.check;

/**
 * 风险等级。
 *
 * <p>HIGH 直接影响接入（密钥泄露、绑定 Windows 环境、核心路径写死）；
 * MEDIUM 需要改造但不阻塞；LOW 建议优化。
 */
public enum Severity {
    HIGH,
    MEDIUM,
    LOW
}
