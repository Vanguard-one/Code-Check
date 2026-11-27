package com.psycare.ai.check.checker;

import com.psycare.ai.check.CheckCategory;
import com.psycare.ai.check.Finding;
import com.psycare.ai.check.ScanContext;

import java.util.List;

/**
 * 一个检测维度的实现。
 *
 * <p>只有两个职责：判断「这个仓库有什么问题」，产出 {@link Finding}。
 * <b>不负责打分</b> —— 扣多少分是 {@code ScoreCalculator} 的策略，
 * 改权重不应该回来动检查逻辑。
 */
public interface Checker {

    CheckCategory category();

    void check(ScanContext ctx, List<Finding> out);
}
