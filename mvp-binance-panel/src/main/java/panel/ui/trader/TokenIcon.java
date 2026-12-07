package panel.ui.trader;

import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
import javafx.scene.shape.Polygon;
import javafx.scene.text.Font;
import javafx.scene.text.FontWeight;
import javafx.scene.text.Text;

/** Ícones das moedas da carteira DEX, desenhados aqui (nada baixado): ETH e WETH com o losango, USDC com o cifrão. */
public final class TokenIcon {
    private TokenIcon() {
    }

    public static Node of(String symbol, double size) {
        String s = symbol == null ? "" : symbol.toUpperCase();
        Circle bg = new Circle(size / 2);
        StackPane p = new StackPane(bg);
        switch (s) {
            case "ETH" -> {
                bg.setFill(Color.web("#627EEA"));
                p.getChildren().add(diamond(size, Color.WHITE));
            }
            case "WETH" -> {
                bg.setFill(Color.web("#EC1C79"));
                p.getChildren().add(diamond(size, Color.WHITE));
            }
            case "USDC" -> {
                bg.setFill(Color.web("#2775CA"));
                Text t = new Text("$");
                t.setFill(Color.WHITE);
                t.setFont(Font.font("System", FontWeight.BOLD, size * 0.62));
                p.getChildren().add(t);
            }
            default -> {
                bg.setFill(Color.web(switch (s) {
                    case "WBTC", "BTC" -> "#F7931A";
                    case "ARB" -> "#28A0F0";
                    case "LINK" -> "#2A5ADA";
                    case "UNI" -> "#FF007A";
                    case "GMX" -> "#2D42FC";
                    case "PENDLE" -> "#16A085";
                    case "AAVE" -> "#B6509E";
                    default -> "#3A4152";
                }));
                Text t = new Text(s.isEmpty() ? "?" : s.equals("WBTC") || s.equals("BTC") ? "₿" : s.substring(0, 1));
                t.setFill(Color.WHITE);
                t.setFont(Font.font("System", FontWeight.BOLD, size * 0.5));
                p.getChildren().add(t);
            }
        }
        p.setMinSize(size, size);
        p.setPrefSize(size, size);
        p.setMaxSize(size, size);
        p.setMouseTransparent(true);
        return p;
    }

    /** Losango do ETH: metade de cima e de baixo, a de baixo um pouco mais clara. */
    private static Node diamond(double size, Color c) {
        double w = size * 0.30;
        double h = size * 0.58;
        Polygon top = new Polygon(0, 0, w, h * 0.58, 0, h * 0.72, -w, h * 0.58);
        top.setFill(c);
        Polygon bottom = new Polygon(0, h * 0.80, w, h * 0.66, 0, h, -w, h * 0.66);
        bottom.setFill(c.deriveColor(0, 1, 1, 0.75));
        StackPane d = new StackPane(new javafx.scene.Group(top, bottom));
        d.setMouseTransparent(true);
        return d;
    }

    /** Ícone + valor + símbolo numa linha, para o diário e os saldos. */
    public static HBox amount(String value, String symbol, double size, String... valueStyles) {
        Label v = panel.ui.Ui.label(value + " " + symbol, valueStyles.length == 0 ? new String[] {"mono"} : valueStyles);
        v.setWrapText(false);
        HBox h = new HBox(6, of(symbol, size), v);
        h.setAlignment(Pos.CENTER_LEFT);
        return h;
    }
}
