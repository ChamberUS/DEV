package panel.tradeview;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import panel.model.BotLive;
import panel.model.TraderSnapshot;

/** O bot vivo no Desk: mostra o que pensa, o próximo passo e o que fez (atividade, marcas e níveis no gráfico); sem bot volta ao snapshot. */
class DeskBotLiveTest {
    private static BotLive pilot(TraderSnapshot t) {
        long at = t.candles.get(t.candles.size() - 3).openTimeMs() + 5_000;
        double px = t.candles.getLast().close();
        return new BotLive("byx-pilot", "BYX Pilot", "DEMO", true, "RUNNING", "TRENDING_UP", "SETUP_LONG", "ENTERED", null, 0, "CALM",
                500_100, 500_000, 100, 0.02, 1, 1, 0.1, px,
                List.of(new BotLive.Position("FUTURES", "LONG", 1.5, px, px - 10, px + 20, 12, at)),
                List.of(new BotLive.Event(at + 1, "OPEN", "PULLBACK_LONG", "LONG", "FUTURES", px, Double.NaN),
                        new BotLive.Event(at, "SETUP", "SETUP_LONG", "LONG", null, px, Double.NaN)),
                List.of(new BotLive.Fill(at, "FUTURES", "OPEN", "LONG", 1.5, px, 0.9, 0, "PULLBACK_LONG")), at + 10, 0, "SELECTIVE", 100, 0.05, 1.5 * px);
    }

    @Test
    void liveBotShowsThinkingNextStepActivityAndChartMarks() throws Exception {
        DeskHarness.fx(() -> {
            TraderSnapshot t = DeskFixtures.live(11);
            DeskHarness d = DeskHarness.open(1920, 1080, t);
            d.desk.applyBot(pilot(t));
            String text = String.join(" | ", DeskNodes.visibleTexts(d.desk.botFull())) + " | " + String.join(" | ", DeskNodes.visibleTexts(d.desk.activity()))
                    + " | " + String.join(" | ", DeskNodes.visibleTexts(d.desk.chart()));
            assertTrue(text.contains("BYX Pilot"), text);
            assertTrue(text.contains("Holding a long position"), text);
            assertTrue(text.contains("Exit at the stop, the target or a trend break"), text);
            assertTrue(text.contains("Entered on Futures"), text);
            assertFalse(text.contains("Adaptive Trader"), text);
            assertEquals(1, d.desk.chart().chart().marks().size(), "the entry is marked on the chart");
            d.desk.applyBot(null);
            text = String.join(" | ", DeskNodes.visibleTexts(d.desk.botFull()));
            assertFalse(text.contains("Holding a long position"), text);
            assertEquals(0, d.desk.chart().chart().marks().size());
            d.close();
        });
    }

    @Test
    void bottomTabsListTheBotsPositionOrdersTradesAndActivity() throws Exception {
        DeskHarness.fx(() -> {
            TraderSnapshot t = DeskFixtures.live(11);
            DeskHarness d = DeskHarness.open(1920, 1080, t);
            d.desk.applyBot(pilot(t));
            var b = d.desk.blotter();
            assertEquals("Positions " + (t.positions + 1), b.button(BlotterPanel.Tab.POSITIONS).getText());
            assertEquals("Orders " + (t.orders + 2), b.button(BlotterPanel.Tab.ORDERS).getText(), "stop and target are working orders");
            assertTrue(b.table(BlotterPanel.Tab.POSITIONS).getItems().stream().anyMatch(r -> r[0].equals("ETHUSDT Perp") && r[1].equals("LONG")));
            var orders = b.table(BlotterPanel.Tab.ORDERS).getItems().stream().map(r -> r[2] + ":" + r[6]).toList();
            assertTrue(orders.containsAll(List.of("Stop:Working", "Target:Working", "Market:Filled")), orders.toString());
            String[] fill = b.table(BlotterPanel.Tab.TRADES).getItems().getLast();
            assertEquals("ETHUSDT Perp", fill[1]);
            assertEquals("BUY", fill[2]);
            assertEquals("0.90", fill[5], "the fee is shown");
            assertEquals(t.activityRows.size() + 2, b.table(BlotterPanel.Tab.ACTIVITY).getItems().size());
            assertEquals(t.signalRows.size() + 1, b.table(BlotterPanel.Tab.SIGNALS).getItems().size(), "the setup is a signal");
            int trades = b.table(BlotterPanel.Tab.TRADES).getItems().size();
            d.desk.applyBot(null);
            assertEquals(trades - 1, b.table(BlotterPanel.Tab.TRADES).getItems().size(), "without the bot only the account rows stay");
            d.close();
        });
    }

    @Test
    void chartZoomsPansAndReturnsToTheLatestCandle() throws Exception {
        DeskHarness.fx(() -> {
            TraderSnapshot t = DeskFixtures.live(11);
            DeskHarness d = DeskHarness.open(1920, 1080, t);
            var chart = d.desk.chart().chart();
            int before = chart.visibleBars();
            chart.zoomIn();
            assertTrue(chart.visibleBars() < before, before + " -> " + chart.visibleBars());
            assertTrue(chart.following());
            chart.zoomOut();
            chart.zoomOut();
            chart.resetView();
            assertTrue(chart.following());
            d.desk.header().timeframe().click(1);
            assertEquals(5, chart.interval(), "5m candles are built from the 1m feed");
            assertTrue(d.desk.chart().chart().legendText().isEmpty() || d.desk.chart().chart().legendText().startsWith("O "));
            d.close();
        });
    }

    @Test
    void withoutAnAccountTheMetricsShowTheBotMarkedAsDemo() throws Exception {
        DeskHarness.fx(() -> {
            TraderSnapshot t = DeskFixtures.live(11);
            DeskHarness d = DeskHarness.open(1920, 1080, t);
            assertEquals("N/A", d.desk.metrics().cells().get(0).value().getText());
            BotLive b = pilot(t);
            d.desk.applyBot(b);
            var m = d.desk.metrics().cells();
            assertEquals(panel.util.Fmt.price(500_100.0), m.get(0).value().getText());
            assertEquals("BYX Pilot · DEMO", m.get(0).reason().getText());
            assertEquals(panel.util.Fmt.signed(100.0, ""), m.get(1).value().getText());
            assertEquals(panel.util.Fmt.price(b.exposure()), m.get(2).value().getText());
            assertTrue(m.get(3).value().getText().startsWith("-"), m.get(3).value().getText());
            assertEquals(4, m.size(), "no Data age box");
            d.desk.applyBot(null);
            assertEquals("N/A", d.desk.metrics().cells().get(0).value().getText());
            d.close();
        });
    }
}
