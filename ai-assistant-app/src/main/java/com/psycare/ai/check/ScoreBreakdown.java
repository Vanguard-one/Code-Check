package com.psycare.ai.check;

import java.util.ArrayList;
import java.util.List;

/**
 * 评分明细。四维各 25 分，每一条扣分都必须带 {@link Deduction#getReason()}，
 * 保证界面上任何一个数字都能被追溯 —— 黑箱评分在接入评审里没有说服力。
 */
public class ScoreBreakdown {

    /** 每维满分。四维等权，改这里必须同步改前端雷达图的最大值。 */
    public static final int DIMENSION_MAX = 25;

    private int docScore;
    private int depScore;
    private int portabilityScore;
    private int securityScore;
    private List<Deduction> deductions = new ArrayList<>();

    public ScoreBreakdown() {
    }

    public void deduct(String dimension, int points, String reason) {
        deductions.add(new Deduction(dimension, -Math.abs(points), reason));
    }

    public boolean hasDeductionOf(String dimension) {
        return deductions.stream().anyMatch(d -> d.dimension.equals(dimension));
    }

    public int getDocScore() {
        return docScore;
    }

    public void setDocScore(int docScore) {
        this.docScore = docScore;
    }

    public int getDepScore() {
        return depScore;
    }

    public void setDepScore(int depScore) {
        this.depScore = depScore;
    }

    public int getPortabilityScore() {
        return portabilityScore;
    }

    public void setPortabilityScore(int portabilityScore) {
        this.portabilityScore = portabilityScore;
    }

    public int getSecurityScore() {
        return securityScore;
    }

    public void setSecurityScore(int securityScore) {
        this.securityScore = securityScore;
    }

    public List<Deduction> getDeductions() {
        return deductions;
    }

    public void setDeductions(List<Deduction> deductions) {
        this.deductions = deductions;
    }

    /** 单条扣分记录：维度 / 分值（负数）/ 依据。 */
    public static class Deduction {

        private String dimension;
        private int points;
        private String reason;

        public Deduction() {
        }

        public Deduction(String dimension, int points, String reason) {
            this.dimension = dimension;
            this.points = points;
            this.reason = reason;
        }

        public String getDimension() {
            return dimension;
        }

        public void setDimension(String dimension) {
            this.dimension = dimension;
        }

        public int getPoints() {
            return points;
        }

        public void setPoints(int points) {
            this.points = points;
        }

        public String getReason() {
            return reason;
        }

        public void setReason(String reason) {
            this.reason = reason;
        }
    }
}
