package io.github.atengk.job.core.security;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;

/**
 * 实时 DNS 解析函数式接口，用于防 SSRF 护栏在每次建连与重定向前解析全部目标 IP。
 *
 * <p>默认实现委托 {@link InetAddress#getAllByName(String)}，测试及特殊网络环境可注入自定义实现
 * 以稳定复现多 A 记录、DNS 故障与 DNS Rebinding 场景。</p>
 *
 * @author Ateng
 * @since 2026-12-29
 */
@FunctionalInterface
public interface DnsResolver {

    /**
     * 解析主机名或 IP 字面量对应的全部 {@link InetAddress}。
     *
     * @param host 主机名或 IP 字面量（不含方括号）
     * @return 解析得到的全部 IP 列表
     * @throws UnknownHostException 主机不可解析时抛出
     */
    List<InetAddress> resolve(String host) throws UnknownHostException;

    /**
     * 返回基于 JDK 标准库 {@link InetAddress#getAllByName(String)} 的默认解析器。
     *
     * @return 系统默认 DNS 解析器
     */
    static DnsResolver systemDefault() {
        return host -> List.of(InetAddress.getAllByName(host));
    }
}
