# eth-serv: reinício automático (2026-12-06)

## O que já voltava sozinho
Quase tudo no eth-serv já é serviço do systemd e volta no boot sem ninguém entrar: console/Pixel Boot (tela do iMac), sentinel, milestones, chrony/NTP, firewall, timers do piloto, Tailscale e SSH. Nada disso é alterado aqui.

## O que este pacote resolve
1. **Nó BYX (`byxd`)**: hoje é iniciado à mão (`nohup`) e **não volta** depois de reiniciar. Passa a ser o serviço `byx-node.service`:
   - sobe no boot, sem precisar de login;
   - reinicia sozinho se cair (até 5 vezes em 10 min);
   - no desligamento recebe SIGTERM e tem até 90 s para fechar o banco de dados com segurança;
   - só pode gravar na própria pasta (`~/byx-node`); portas continuam só em 127.0.0.1.
2. **Queda de energia**: o iMac fica desligado quando a luz volta. O serviço `eth-serv-power-restore` muda um único bit do chipset (Z68, registro 0xA4, bit AFTERG3_EN) para ele **ligar sozinho** quando a energia voltar. Roda a cada boot porque a bateria do relógio pode apagar o ajuste.

## "Voltar com o mesmo login"
Os serviços não precisam de ninguém logado: o systemd os inicia como o usuário certo (`buynnex` para o nó). Não ativei login automático no console, porque isso daria um terminal aberto para qualquer um na frente do iMac. A tela continua mostrando o Pixel Boot como hoje.
No app BYX no Mac, a sessão de 3 dias é do Mac e não depende do eth-serv. O túnel SSH do "BYX Teste eth-serv" cai quando o eth-serv reinicia: basta abrir o `.command` de novo.

## Instalar (você, com sudo, no eth-serv)
```
cd ~/eth-serv-autorestart-20261206
sha256sum -c SHA256SUMS
sudo bash install.sh
```
O instalador confere os arquivos, guarda o estado atual para rollback, para o nó antigo com segurança, instala e liga os dois serviços e mostra a altura do bloco. Log: `/var/log/eth-serv-autorestart-install.log`.

## Testar
1. Reinício normal: `sudo reboot`. Depois, `sh ~/eth-serv-autorestart-20261206/check.sh` → `byx-node active` e a altura do bloco subindo.
2. Queda de energia (opcional, recomendado uma vez): com tudo rodando, tire o iMac da tomada por ~10 s e ligue de novo **sem apertar o botão**. Ele deve ligar sozinho; depois rode `check.sh`.

## Desfazer
`sudo sh rollback.sh` → remove os dois serviços, devolve o bit do chipset ao valor original e volta o nó ao modo antigo (`nohup`).

## Limites
- Não há nobreak (UPS). Um corte de luz desliga o iMac na hora; o nó normalmente se recupera, mas um nobreak é a proteção real para o disco e o banco do nó.
- O serviço `ethusdt-v2-pilot-recovery.service` já estava com falha desde 2026-12-01 (piloto ETHUSDT encerrado). Não foi mexido.
