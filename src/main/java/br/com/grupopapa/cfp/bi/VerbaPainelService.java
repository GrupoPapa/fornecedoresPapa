package br.com.grupopapa.cfp.bi;

import br.com.grupopapa.cfp.domain.Fornecedor;
import br.com.grupopapa.cfp.exception.NegocioException;
import br.com.grupopapa.cfp.repository.FornecedorRepository;
import br.com.grupopapa.cfp.security.UsuarioAutenticado;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Regras do painel de verbas (porta de verbas_painel_service.py; conferidas contra a rotina 1809).
 *
 *  Saldo a receber = debitos (TIPO 'D') - baixas (TIPO 'C') da PCMOVCRFOR.
 *  "A aplicar" tem dois criterios:
 *   - BRUTO   = valor - aplicado (identico a coluna "Saldo a Aplic." da 1809; usado na pendencia);
 *   - EFETIVO = zera verba ja baixada ou cancelada (usado no card, para nao inflar a pendencia).
 *  Status (precedencia): CANCELADA > BAIXADA > BAIXA_PARCIAL > APLICADA > APLICACAO_PARCIAL > A_APLICAR > A_APURAR.
 *  VERBAREBCMVAPURAR = 'S' nasce com VALOR = 0 e NAO e descartada (vira "A apurar").
 */
@Service
public class VerbaPainelService {

    private static final double EPS = 0.01;
    private static final List<String> STATUS = List.of("A_APURAR", "A_APLICAR", "APLICACAO_PARCIAL", "APLICADA",
            "BAIXA_PARCIAL", "BAIXADA", "CANCELADA");

    private final VerbaPainelRepository repo;
    private final FornecedorRepository fornecedorRepository;
    private final LocalDate inicioPadrao;

    public VerbaPainelService(VerbaPainelRepository repo, FornecedorRepository fornecedorRepository,
                              @Value("${app.verbas.data-inicio-padrao:2026-08-01}") String inicioPadrao) {
        this.repo = repo;
        this.fornecedorRepository = fornecedorRepository;
        this.inicioPadrao = LocalDate.parse(inicioPadrao);
    }

    public Map<String, Object> painel(UsuarioAutenticado logado, LocalDate inicio, LocalDate fim, Long fornecedorIdAdmin) {
        LocalDate fimN = fim == null ? LocalDate.now() : fim;
        LocalDate iniN = inicio == null ? inicioPadrao : inicio;
        if (iniN.isBefore(LocalDate.of(2000, 1, 1))) iniN = LocalDate.of(2000, 1, 1);
        if (fimN.isBefore(iniN)) fimN = iniN;

        Long codGrupo = null;
        Long fornId = logado.isAdmin() ? fornecedorIdAdmin : logado.getFornecedorId();
        if (fornId != null) {
            Fornecedor fo = fornecedorRepository.findById(fornId)
                    .orElseThrow(() -> new NegocioException("Fornecedor nao encontrado."));
            if (fo.getCodFornecedorErp() == null) throw new NegocioException("Fornecedor sem codigo no WinThor.");
            codGrupo = fo.getCodFornecedorErp();
        } else if (!logado.isAdmin()) {
            throw new NegocioException("Usuario sem fornecedor vinculado.");
        }

        List<Map<String, Object>> verbas = new ArrayList<>();
        for (Map<String, Object> l : repo.buscar(iniN, fimN, codGrupo)) verbas.add(enriquecer(l));

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("dataInicio", iniN);
        r.put("dataFim", fimN);
        r.put("truncado", verbas.size() >= VerbaPainelRepository.LIMITE_LINHAS);
        r.put("limite", VerbaPainelRepository.LIMITE_LINHAS);
        r.put("visaoGeral", codGrupo == null);
        r.put("kpis", kpis(verbas));
        r.put("porStatus", porStatus(verbas));
        r.put("porFilial", agrupar(verbas, v -> (String) v.get("codFilial"), v -> null, 0));
        r.put("porTipo", agrupar(verbas, v -> txt(v.get("codTipoVerba")), v -> (String) v.get("tipoVerba"), 0));
        r.put("porConta", agrupar(verbas, v -> txt(v.get("codConta")), v -> (String) v.get("conta"), 10));
        r.put("porFornecedor", agrupar(verbas, v -> txt(v.get("codFornec")), v -> (String) v.get("fornecedor"), 10));
        r.put("verbas", verbas);
        return r;
    }

    public Map<String, Object> detalhe(UsuarioAutenticado logado, long numVerba) {
        if (!logado.isAdmin()) {
            Long cod = repo.codFornecDaVerba(numVerba);
            Long meu = logado.getFornecedor() == null ? null : logado.getFornecedor().getCodFornecedorErp();
            if (cod == null || meu == null || !repo.mesmoGrupo(cod, meu)) {
                throw new NegocioException("Verba nao encontrada.");
            }
        }
        return repo.detalhe(numVerba, logado.isAdmin());
    }

    // ------------------------------------------------------------------ regras

    static String classificarStatus(boolean cancelada, double valor, double aplicado, double debito, double baixado,
                                    boolean apurar) {
        if (cancelada) return "CANCELADA";
        if (valor <= EPS && apurar) return "A_APURAR";
        if (baixado > EPS) return (debito - baixado) <= EPS ? "BAIXADA" : "BAIXA_PARCIAL";
        if (aplicado > EPS) return aplicado >= (valor - EPS) && valor > EPS ? "APLICADA" : "APLICACAO_PARCIAL";
        return valor > EPS ? "A_APLICAR" : "A_APURAR";
    }

    private static Map<String, Object> enriquecer(Map<String, Object> l) {
        double valor = d(l.get("VALOR")), aplicado = d(l.get("VLAPLICADO")),
                debito = d(l.get("VLDEBITO")), baixado = d(l.get("VLBAIXADO"));
        double saldo = debito - baixado;                               // D - C
        boolean apurar = "S".equalsIgnoreCase(txt(l.get("VERBAREBCMVAPURAR")));
        String status = classificarStatus(l.get("DTCANCEL") != null, valor, aplicado, debito, baixado, apurar);
        double aAplicarBruto = Math.max(valor - aplicado, 0);
        double aAplicar = "BAIXADA".equals(status) || "CANCELADA".equals(status) ? 0 : aAplicarBruto;

        boolean temReceber = saldo > EPS, temAplicar = aAplicarBruto > EPS;
        String pend = "CANCELADA".equals(status) ? "CANCELADA"
                : temReceber && temAplicar ? "RECEBER_APLICAR"
                : temReceber ? "SO_RECEBER" : temAplicar ? "SO_APLICAR" : "SEM_SALDO";

        LocalDate hoje = LocalDate.now();
        LocalDate venc = data(l.get("DTVENC")), emissao = data(l.get("DTEMISSAO"));
        boolean vencida = venc != null && venc.isBefore(hoje) && saldo > EPS && !"CANCELADA".equals(status);

        Map<String, Object> v = new LinkedHashMap<>();
        v.put("numVerba", l.get("NUMVERBA"));
        v.put("codFilial", txt(l.get("CODFILIAL")));
        v.put("codFornec", l.get("CODFORNEC"));
        v.put("fornecedor", txt(l.get("FORNECEDOR")));
        v.put("codConta", l.get("CODCONTA"));
        v.put("conta", txt(l.get("CONTA_DESCRICAO")));
        v.put("codTipoVerba", l.get("CODTIPOVERBA"));
        v.put("tipoVerba", txt(l.get("TIPOVERBA_DESCRICAO")));
        v.put("formaPgto", txt(l.get("FORMAPGTO")));
        v.put("origem", txt(l.get("ORIGEM")));
        v.put("rotinaLanc", l.get("ROTINALANC"));
        v.put("numPed", l.get("NUMPED"));
        v.put("emissao", emissao);
        v.put("vencimento", venc);
        v.put("dtApuracao", data(l.get("DTAPURACAO")));
        v.put("valor", r2(valor));
        v.put("aplicado", r2(aplicado));
        v.put("aAplicar", r2(aAplicar));
        v.put("aAplicarBruto", r2(aAplicarBruto));
        v.put("debito", r2(debito));
        v.put("baixado", r2(baixado));
        v.put("saldo", r2(saldo));
        v.put("percAplicado", valor > EPS ? r2(aplicado / valor * 100) : 0);
        v.put("percBaixado", debito > EPS ? r2(baixado / debito * 100) : 0);
        v.put("status", status);
        v.put("pendencia", pend);
        v.put("vencida", vencida);
        v.put("diasVencida", vencida ? ChronoUnit.DAYS.between(venc, hoje) : 0);
        v.put("diasParaVencer", venc != null && !venc.isBefore(hoje) ? ChronoUnit.DAYS.between(hoje, venc) : null);
        v.put("diasParada", emissao != null && "RECEBER_APLICAR".equals(pend) ? ChronoUnit.DAYS.between(emissao, hoje) : 0);
        v.put("qtAplicacoes", l.get("QTAPLICACOES"));
        v.put("dtUltAplic", data(l.get("DTULTAPLIC")));
        v.put("qtBaixas", l.get("QTBAIXAS"));
        v.put("dtUltBaixa", data(l.get("DTULTBAIXA")));
        v.put("qtPedidosVinc", l.get("QTPEDIDOS_VINC"));
        String hist = (Objects.toString(txt(l.get("REFERENCIA")), "") + " " + Objects.toString(txt(l.get("REFERENCIA1")), "")).trim();
        v.put("historico", hist.isEmpty() ? null : hist);
        return v;
    }

    private static Map<String, Object> kpis(List<Map<String, Object>> vs) {
        List<Map<String, Object>> at = vs.stream().filter(v -> !"CANCELADA".equals(v.get("status"))).toList();
        Map<String, Object> k = new LinkedHashMap<>();
        double lancado = soma(at, "valor", v -> true), aplicado = soma(at, "aplicado", v -> true),
                baixado = soma(at, "baixado", v -> true);
        k.put("qtVerbas", vs.size());
        k.put("qtAtivas", at.size());
        k.put("vlLancado", lancado);
        k.put("vlAplicado", aplicado);
        k.put("vlAAplicar", soma(at, "aAplicar", v -> true));
        k.put("qtAAplicar", at.stream().filter(v -> d(v.get("aAplicar")) > EPS).count());
        k.put("qtAplicadas", at.stream().filter(v -> d(v.get("aplicado")) > EPS).count());
        k.put("qtBaixadas", at.stream().filter(v -> d(v.get("baixado")) > EPS).count());
        k.put("vlBaixado", baixado);
        k.put("vlSaldo", soma(at, "saldo", v -> true));
        k.put("qtVencidas", vs.stream().filter(v -> Boolean.TRUE.equals(v.get("vencida"))).count());
        k.put("vlVencidas", soma(vs, "saldo", v -> Boolean.TRUE.equals(v.get("vencida"))));
        k.put("qtAApurar", vs.stream().filter(v -> "A_APURAR".equals(v.get("status"))).count());
        k.put("qtParadas", vs.stream().filter(v -> "RECEBER_APLICAR".equals(v.get("pendencia"))).count());
        k.put("vlParadas", soma(vs, "valor", v -> "RECEBER_APLICAR".equals(v.get("pendencia"))));
        k.put("diasParadaMax", vs.stream().mapToLong(v -> ((Number) v.get("diasParada")).longValue()).max().orElse(0));
        // disponivel / vencendo: vencendo e SUBCONJUNTO do disponivel, nao parcela
        k.put("vlDisponivel", soma(vs, "saldo", v -> d(v.get("saldo")) > EPS));
        k.put("vlVencendo30Dias", soma(vs, "saldo", v -> d(v.get("saldo")) > EPS && v.get("diasParaVencer") != null
                && ((Number) v.get("diasParaVencer")).longValue() <= 30));
        k.put("percAplicado", lancado > 0 ? r1(aplicado / lancado * 100) : 0);
        k.put("percBaixado", lancado > 0 ? r1(baixado / lancado * 100) : 0);
        Map<String, Long> pend = new LinkedHashMap<>();
        for (String p : List.of("RECEBER_APLICAR", "SO_RECEBER", "SO_APLICAR", "SEM_SALDO", "CANCELADA")) {
            pend.put(p, vs.stream().filter(v -> p.equals(v.get("pendencia"))).count());
        }
        k.put("contagemPendencia", pend);
        return k;
    }

    private static List<Map<String, Object>> porStatus(List<Map<String, Object>> vs) {
        List<Map<String, Object>> r = new ArrayList<>();
        for (String s : STATUS) {
            List<Map<String, Object>> g = vs.stream().filter(v -> s.equals(v.get("status"))).toList();
            if (g.isEmpty()) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("status", s);
            m.put("qt", g.size());
            m.put("valor", soma(g, "valor", v -> true));
            m.put("saldo", soma(g, "saldo", v -> true));
            r.add(m);
        }
        r.sort(Comparator.comparing((Map<String, Object> m) -> (Double) m.get("valor")).reversed());
        return r;
    }

    private static List<Map<String, Object>> agrupar(List<Map<String, Object>> vs, Function<Map<String, Object>, String> chave,
                                                     Function<Map<String, Object>, String> rotulo, int limite) {
        Map<String, Map<String, Object>> acc = new LinkedHashMap<>();
        for (Map<String, Object> v : vs) {
            if ("CANCELADA".equals(v.get("status"))) continue;
            String k = chave.apply(v);
            k = k == null || k.isBlank() ? "(nao informado)" : k.trim();
            String rot = rotulo.apply(v);
            String kk = k;
            Map<String, Object> it = acc.computeIfAbsent(k, x -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("chave", kk);
                m.put("label", rot == null || rot.isBlank() ? kk : rot.trim());
                m.put("qt", 0);
                for (String c : List.of("valor", "aplicado", "baixado", "saldo")) m.put(c, 0d);
                return m;
            });
            it.put("qt", (Integer) it.get("qt") + 1);
            for (String c : List.of("valor", "aplicado", "baixado", "saldo")) {
                it.put(c, r2((Double) it.get(c) + d(v.get(c))));
            }
        }
        List<Map<String, Object>> l = new ArrayList<>(acc.values());
        l.sort(Comparator.comparing((Map<String, Object> m) -> (Double) m.get("valor")).reversed());
        return limite > 0 && l.size() > limite ? l.subList(0, limite) : l;
    }

    // ------------------------------------------------------------------ apoio

    private static double soma(List<Map<String, Object>> vs, String campo, Predicate<Map<String, Object>> filtro) {
        return r2(vs.stream().filter(filtro).mapToDouble(v -> d(v.get(campo))).sum());
    }

    private static double d(Object o) {
        if (o instanceof Number n) return n.doubleValue();
        if (o == null) return 0;
        try {
            return Double.parseDouble(o.toString());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static double r2(double v) {
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    private static double r1(double v) {
        return BigDecimal.valueOf(v).setScale(1, RoundingMode.HALF_UP).doubleValue();
    }

    private static String txt(Object o) {
        return o == null ? null : o.toString().trim();
    }

    private static LocalDate data(Object o) {
        if (o instanceof java.sql.Timestamp t) return t.toLocalDateTime().toLocalDate();
        if (o instanceof java.sql.Date dd) return dd.toLocalDate();
        if (o instanceof java.time.LocalDateTime t) return t.toLocalDate();
        if (o instanceof LocalDate dd) return dd;
        return null;
    }
}
