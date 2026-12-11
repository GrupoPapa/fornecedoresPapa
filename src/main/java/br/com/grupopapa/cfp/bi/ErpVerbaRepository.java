package br.com.grupopapa.cfp.bi;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Verbas do fornecedor no WinThor (conferido contra a rotina 1809).
 *
 *  - PCVERBA: cadastro da verba (numero, fornecedor, emissao, vencimento, VALOR, FORMAPGTO);
 *  - PCAPLICVERBA: aplicacoes da verba (VLAPLIC). VLAPLIC negativo e estorno (CODFUNCREBAIXA nulo).
 *
 * Regra de sinal: saldo a receber = PCVERBA.VALOR - SUM(PCAPLICVERBA.VLAPLIC).
 *   Positivo = a PMC ainda tem esse valor a receber do fornecedor. Estorno (VLAPLIC < 0) devolve ao saldo.
 *
 * Verbas com VERBAREBCMVAPURAR = 'S' nascem com VALOR = 0 (valor ainda a apurar): NAO sao descartadas
 * (a 1801 some com elas ao filtrar VALOR > 0); vao marcadas como "a apurar", sem saldo.
 *
 * Lido com SELECT * e nomes alternativos de coluna, porque o layout varia entre versoes do WinThor.
 */
@Repository
public class ErpVerbaRepository {

    private static final Logger log = LoggerFactory.getLogger(ErpVerbaRepository.class);

    private final JdbcTemplate jdbc;

    public ErpVerbaRepository(@Qualifier("erpJdbcTemplate") JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * @param formaPgto D (dinheiro), M (mercadoria/bonificacao) ou o que vier gravado (DIN., MERC. ...)
     * @param aApurar   VERBAREBCMVAPURAR = 'S' com VALOR = 0: o valor ainda sera apurado
     */
    public record Verba(Long numVerba, Long codFornec, LocalDate emissao, LocalDate vencimento,
                        BigDecimal valor, BigDecimal aplicado, BigDecimal saldo, String formaPgto,
                        boolean aApurar, String historico) { }

    public record Resultado(List<Verba> verbas, boolean aplicacoesLidas, String aviso) { }

    public Resultado verbas(Collection<Long> codFornecs) {
        List<Long> cods = codFornecs.stream().filter(c -> c != null).distinct().toList();
        if (cods.isEmpty()) return new Resultado(List.of(), false, null);

        // IN do Oracle aceita no maximo 1000 itens: le em blocos
        List<Map<String, Object>> linhas = new ArrayList<>();
        for (List<Long> bloco : blocos(cods)) {
            linhas.addAll(jdbc.queryForList("SELECT * FROM PCVERBA WHERE CODFORNEC IN (" + marcadores(bloco) + ")",
                    bloco.toArray()));
        }

        List<Map<String, Object>> validas = new ArrayList<>();
        for (Map<String, Object> m : linhas) {
            Map<String, Object> l = maiusculas(m);
            if (v(l, "DTCANCEL", "DTCANCELAMENTO", "DTEXCLUSAO") != null) continue;
            validas.add(l);
        }
        validas.sort(Comparator.comparing((Map<String, Object> l) -> numero(v(l, "NUMVERBA")),
                Comparator.nullsLast(Comparator.reverseOrder())));

        // aplicacoes (VLAPLIC; negativo = estorno, que volta para o saldo)
        Map<Long, BigDecimal> aplicado = new HashMap<>();
        boolean lidas = false;
        String aviso = null;
        List<Long> nums = validas.stream().map(l -> numero(v(l, "NUMVERBA"))).filter(n -> n != null).toList();
        if (!nums.isEmpty()) {
            try {
                for (List<Long> bloco : blocos(nums)) {
                    jdbc.query("SELECT NUMVERBA, NVL(SUM(VLAPLIC),0) VLAPLIC FROM PCAPLICVERBA"
                                    + " WHERE NUMVERBA IN (" + marcadores(bloco) + ") GROUP BY NUMVERBA",
                            rs -> { aplicado.put(rs.getLong("NUMVERBA"), rs.getBigDecimal("VLAPLIC")); }, bloco.toArray());
                }
                lidas = true;
            } catch (DataAccessException e) {
                log.warn("Verbas: aplicacoes (PCAPLICVERBA) nao lidas: {}", e.getMostSpecificCause().getMessage());
                aviso = "Não foi possível ler as aplicações das verbas (PCAPLICVERBA): o saldo não foi calculado.";
            }
        }

        List<Verba> r = new ArrayList<>();
        for (Map<String, Object> l : validas) {
            Long num = numero(v(l, "NUMVERBA"));
            BigDecimal valor = dec(v(l, "VALOR"));
            boolean aApurar = "S".equalsIgnoreCase(texto(v(l, "VERBAREBCMVAPURAR")))
                    && (valor == null || valor.signum() == 0);
            BigDecimal apl = aplicado.getOrDefault(num, BigDecimal.ZERO);
            BigDecimal saldo = !lidas || aApurar ? null
                    : (valor == null ? BigDecimal.ZERO : valor).subtract(apl);
            r.add(new Verba(num, numero(v(l, "CODFORNEC")),
                    data(v(l, "DTEMISSAO", "DATA", "DTLANC", "DTCADASTRO")),
                    data(v(l, "DTVENC", "DTVENCIMENTO")),
                    valor, lidas ? apl : null, saldo, texto(v(l, "FORMAPGTO")), aApurar,
                    texto(v(l, "HISTORICO", "HISTORICO2", "OBS", "OBSERVACAO", "REFERENCIA"))));
        }
        return new Resultado(r, lidas, aviso);
    }

    /**
     * Grupo de cada codigo (CODFORNECPRINC resolvido): devolve codigo do fornecedor -> codigo principal,
     * para todos os fornecedores dos grupos dos codigos informados (principal e secundarios).
     */
    public Map<Long, Long> grupos(Collection<Long> codigos) {
        List<Long> cods = codigos.stream().filter(c -> c != null).distinct().toList();
        Map<Long, Long> r = new HashMap<>();
        for (List<Long> bloco : blocos(cods)) {
            jdbc.query("""
                    SELECT F.CODFORNEC, NVL(F.CODFORNECPRINC, F.CODFORNEC) PRINC FROM PCFORNEC F
                     WHERE NVL(F.CODFORNECPRINC, F.CODFORNEC) IN
                           (SELECT NVL(X.CODFORNECPRINC, X.CODFORNEC) FROM PCFORNEC X WHERE X.CODFORNEC IN (""" + marcadores(bloco) + "))",
                    rs -> { r.put(rs.getLong("CODFORNEC"), rs.getLong("PRINC")); }, bloco.toArray());
        }
        return r;
    }

    // ------------------------------------------------------------------ apoio

    private static List<List<Long>> blocos(List<Long> lista) {
        List<List<Long>> r = new ArrayList<>();
        for (int i = 0; i < lista.size(); i += 900) r.add(lista.subList(i, Math.min(lista.size(), i + 900)));
        return r;
    }

    private static String marcadores(List<Long> bloco) {
        return bloco.stream().map(c -> "?").collect(Collectors.joining(","));
    }

    private static Map<String, Object> maiusculas(Map<String, Object> m) {
        Map<String, Object> r = new LinkedHashMap<>();
        m.forEach((k, val) -> r.put(k.toUpperCase(), val));
        return r;
    }

    private static Object v(Map<String, Object> l, String... nomes) {
        for (String n : nomes) {
            Object o = l.get(n);
            if (o != null && !(o instanceof String s && s.isBlank())) return o;
        }
        return null;
    }

    private static Long numero(Object o) {
        if (o == null) return null;
        if (o instanceof Number n) return n.longValue();
        try {
            return Long.valueOf(o.toString().trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static BigDecimal dec(Object o) {
        if (o == null) return null;
        if (o instanceof BigDecimal b) return b;
        if (o instanceof Number n) return new BigDecimal(n.toString());
        try {
            return new BigDecimal(o.toString().trim().replace(',', '.'));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static LocalDate data(Object o) {
        if (o instanceof Timestamp t) return t.toLocalDateTime().toLocalDate();
        if (o instanceof java.sql.Date d) return d.toLocalDate();
        if (o instanceof java.time.LocalDateTime t) return t.toLocalDate();
        if (o instanceof LocalDate d) return d;
        return null;
    }

    private static String texto(Object o) {
        return o == null ? null : o.toString().trim();
    }
}
