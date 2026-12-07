package byx.service;

import java.nio.file.Path;

/** Ponto de entrada. --diagnostics somente inspeciona o runtime selado, sem autoridade, Keychain ou rede. O diretório normal nunca vem de argv. */
public final class ServiceMain {
    private ServiceMain() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("--diagnostics")) {
            RuntimeDiagnostics.print();
            return;
        }
        if (args.length != 0) {
            System.err.println("byx-local-service takes no arguments");
            System.exit(2);
        }
        String env = System.getenv("BYX_LOCAL_SERVICE_HOME");
        Path home = env != null && !env.isBlank() ? Path.of(env) : Path.of(System.getProperty("user.home"), ".byx-local-service");
        ServiceInstance service;
        try {
            var allow = byx.service.market.Allowlist.production();
            // feed público ETHUSDT: só roda enquanto há assinante local; hosts/rotas vêm da allowlist fixa, nunca de argumento nem do painel
            var feed = new byx.service.market.MarketFeed(new byx.service.market.JdkWsTransport(allow), new byx.service.market.BoundedHttp(allow),
                    byx.service.market.MarketFeed.Config.production());
            // modo de identidade derivado da assinatura do PRÓPRIO processo (nunca de argumento, ambiente ou arquivo)
            var identity = byx.service.identity.IdentityPolicy.detect(byx.service.identity.AppIdentity.SERVICE_ID, byx.service.identity.AppIdentity.APP_ID);
            // autoridade de autenticação REAL (perfil de produção: ids e diretório próprios; segredos só do cofre de produção). Se não houver autoridade
            // preparada (migração não executada) ou ela não for confiável, TODA autenticação responde AUTHORITY_UNAVAILABLE: não existe fallback.
            var profile = byx.service.auth.AuthProfile.production(home);
            var secrets = profile.secrets();
            var composed = byx.service.auth.AuthComposition.compose(profile, secrets, java.time.Clock.systemUTC(),
                    byx.service.auth.AuthComposition.realProviders(profile, secrets, byx.service.auth.HttpTransport.jdk()));
            var chain = byx.service.chain.ChainConnector.production();
            service = ServiceInstance.start(home, ServiceInstance.Limits.defaults(), feed, identity, new byx.service.auth.AuthIpc(composed.auth()), byx.service.identity.PeerKeys.kernel(), chain, byx.service.tx.TxProduction.disabled(composed.auth(), ServiceInstance.txChain(chain)));
            // primeiro bot (DEMO, carteira simulada): usa o MESMO feed público e as mesmas rotas fixas da allowlist; nenhuma rota de ordem existe aqui
            var botHttp = new byx.service.market.BoundedHttp(allow);
            byx.service.bot.BotEngine.FeedLease lease = new byx.service.bot.BotEngine.FeedLease() {
                public void acquire() {
                    feed.acquire();
                }

                public void release() {
                    feed.release();
                }
            };
            var bot = new byx.service.bot.BotEngine(feed::view, lease, botHttp, home.resolve("bot").resolve("demo-state.json"), java.time.Clock.systemUTC(), true);
            // conta REAL (Binance Spot): a chave fica no Keychain de produção do serviço; o bot só arma por pedido do administrador com código por e-mail
            var realBot = new byx.service.bot.BotEngine(byx.service.bot.BotEngine.Mode.REAL, feed::view, lease, botHttp, home.resolve("bot").resolve("real-state.json"),
                    java.time.Clock.systemUTC(), true);
            var realAccount = new byx.service.bot.RealAccount(secrets, byx.service.trade.SpotTransport.jdk(), System::currentTimeMillis, realBot);
            // DEMO multimoedas na Uniswap/Arbitrum (aprovado em 2026-12-06): carteira simulada própria, só cotações, nada é enviado
            var multiQuoter = new byx.service.dex.ArbitrumQuoter(byx.service.ledger.EvmRpc.Transport.jdk());
            var multi = new byx.service.bot.MultiDemo(botHttp, (c, buy, in) -> multiQuoter.quotePath(buy, c.token(), c.fee(), in),
                    home.resolve("bot").resolve("multi-state.json"), System::currentTimeMillis, true);
            multi.begin();
            service.attachBot(new byx.service.bot.BotIpc(composed.auth(), bot, realBot, realAccount).withMulti(multi), bot, realBot);
            // fase 3: DEMO pode simular o Spot na Uniswap/Arbitrum com cotação REAL (eth_call ao QuoterV2, só leitura; nada é assinado nem enviado)
            bot.offerDex(new byx.service.dex.ArbitrumQuoter(byx.service.ledger.EvmRpc.Transport.jdk()));
            bot.resumeIfRunning();
            // livro-razão, fase 1: carteiras SÓ LEITURA (nós públicos Ethereum/Arbitrum/Base fixos + saldo BYX do conector); nenhuma chave, nenhum envio
            var ledger = new byx.service.ledger.Ledger(home.resolve("ledger"), new byx.service.ledger.EvmRpc(byx.service.ledger.EvmRpc.Transport.jdk()),
                    ServiceInstance.ledgerByx(chain), new byx.service.ledger.PublicPrices(botHttp, System::currentTimeMillis), System::currentTimeMillis);
            service.attachLedger(new byx.service.ledger.LedgerIpc(composed.auth(), ledger));
            ledger.start();
            // fase 2d-1: Safe 2 de 3 pelo painel, SÓ REDE DE TESTE; Touch ID, câmera e envio nas ferramentas Swift do próprio bundle
            var safe = new byx.service.custody.SafeCustody(byx.service.custody.SafeTools.ownBundle(), home.resolve("custody"), System::currentTimeMillis);
            service.attachSafe(new byx.service.custody.SafeIpc(composed.auth(), safe));
            // fase 4a (rede de teste) e 4b-1 (rede REAL, aprovada pelo dono em 2026-12-06): uma carteira do bot por rede, cada uma com a sua chave no
            // Keychain do serviço; nada é automático (só o administrador age). Na rede real, mudar o endereço de devolução pede Touch ID.
            var dexConfirm = byx.service.dextrade.DexConfirm.touchId(byx.service.custody.SafeTools.ownBundle(), home.resolve("custody"));
            var dexAccounts = new java.util.EnumMap<byx.service.dextrade.DexNet, byx.service.dextrade.DexTestAccount>(byx.service.dextrade.DexNet.class);
            for (var dexNet : byx.service.dextrade.DexNet.values()) {
                var dexRpc = new byx.service.dextrade.DexRpc(dexNet, byx.service.dextrade.DexRpc.Transport.jdk(dexNet));
                dexAccounts.put(dexNet, new byx.service.dextrade.DexTestAccount(dexNet, dexConfirm, secrets,
                        key -> new byx.service.dextrade.DexWallet(dexRpc, key, System::currentTimeMillis, Thread::sleep),
                        home.resolve(dexNet.real ? "dexreal" : "dextest").resolve("state.json"), System::currentTimeMillis));
            }
            service.attachDex(new byx.service.dextrade.DexIpc(composed.auth(), dexAccounts));
            Thread realStart = new Thread(realAccount::loadOnStart, "byx-bot-real-start");
            realStart.setDaemon(true);
            realStart.start();
        } catch (RuntimeDir.InsecureException e) {
            System.err.println("refusing to start: " + e.getMessage());
            System.exit(3);
            return;
        }
        Runtime.getRuntime().addShutdownHook(new Thread(service::close));
        service.awaitStop();
    }
}
