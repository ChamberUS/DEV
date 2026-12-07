package byx.service.bot;

/**
 * Limites do bot (iguais no DEMO e no REAL). Herdados do gestor de risco do Adaptive Trader: sem média para baixo, uma posição por mercado,
 * perda diária máxima, número máximo de entradas por dia; acrescidos de risco fixo por operação, teto de exposição e pausa depois de stop.
 */
public record Risk(double riskPerTradePct, double maxPositionPct, double maxDailyLossPct, int maxEntriesPerDay, int cooldownBarsAfterStop, double minRiskReward) {
    public static Risk defaults() {
        return new Risk(0.5, 90.0, 2.0, 6, 2, 1.5);
    }

    /** Quantidade pelo risco: perder no stop ≈ riskPerTradePct do patrimônio da carteira, limitado pelo teto de exposição e pelo caixa. */
    double quantity(double equity, double cash, double price, double stopDistance) {
        if (!(equity > 0 && price > 0 && stopDistance > 0)) {
            return 0;
        }
        double byRisk = equity * riskPerTradePct / 100 / stopDistance;
        double byCap = equity * maxPositionPct / 100 / price;
        double byCash = cash * 0.98 / price; // folga para taxa
        return Math.max(0, Math.min(byRisk, Math.min(byCap, byCash)));
    }
}
