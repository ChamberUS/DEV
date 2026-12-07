package byx.service.dextrade;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;

/** Ensaio MANUAL na rede de TESTE com a chave de gás de teste (sem valor). Não roda na suíte. Uso: DexLiveSmoke <arquivo-da-chave>. */
public final class DexLiveSmoke {
    public static void main(String[] a) throws Exception {
        byte[] k = Evm.unhex(Files.readString(Path.of(a[0])).strip());
        DexNet n = DexNet.ARBITRUM_SEPOLIA;
        DexWallet w = new DexWallet(new DexRpc(n, DexRpc.Transport.jdk(n)), new Evm.Key(k), System::currentTimeMillis, Thread::sleep);
        java.util.Arrays.fill(k, (byte) 0);
        System.out.println("wallet " + w.address() + " " + w.balances());
        System.out.println("wrap " + w.wrap(new BigInteger("2000000000000000")));
        System.out.println("after wrap " + w.balances());
        DexWallet.Swap sell = w.swap(false, new BigInteger("1000000000000000"));
        System.out.println("sell " + sell);
        DexWallet.Swap buy = w.swap(true, BigInteger.valueOf(1_000_000));
        System.out.println("buy " + buy);
        System.out.println("end " + w.balances());
    }
}
