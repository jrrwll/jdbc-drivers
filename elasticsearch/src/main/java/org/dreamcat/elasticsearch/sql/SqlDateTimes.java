package org.dreamcat.elasticsearch.sql;

import net.sf.jsqlparser.expression.BinaryExpression;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.IntervalExpression;
import net.sf.jsqlparser.expression.Parenthesis;
import net.sf.jsqlparser.expression.operators.arithmetic.Addition;
import net.sf.jsqlparser.expression.operators.arithmetic.Subtraction;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.sql.SQLSyntaxErrorException;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class SqlDateTimes {

    private static final String DATE_FORMAT = "strict_date_optional_time_nanos";

    private SqlDateTimes() {
    }

    // JSqlParser 4.9 parses a single interval type token. Preserve the SQL compound qualifiers here.
    static String normalize(String sql) {
        List<SqlTokens> tokens = SqlTokens.scan(sql);
        StringBuilder result = new StringBuilder();
        int copied = 0;
        for (int i = 0; i + 4 < tokens.size(); i++) {
            if (!tokens.get(i).is("INTERVAL")) {
                continue;
            }
            int unit = i + 2;
            if (tokens.get(i + 1).is("+") || tokens.get(i + 1).is("-")) {
                unit++;
            }
            if (unit + 2 >= tokens.size() || !tokens.get(unit + 1).is("TO")) {
                continue;
            }
            Unit first = Unit.parse(tokens.get(unit).text);
            Unit last = Unit.parse(tokens.get(unit + 2).text);
            if (first != null && last != null) {
                result.append(sql, copied, tokens.get(unit).start).append(first.name()).append("_TO_").append(last.name());
                copied = tokens.get(unit + 2).end;
                i = unit + 2;
            }
        }
        return copied == 0 ? sql : result.append(sql, copied, sql.length()).toString();
    }

    static Object value(Expression expression, Instant now) throws SQLException {
        Expression unwrapped = unwrap(expression);
        ZonedDateTime date = date(unwrapped, now);
        return date == null ? SqlSupport.literal(expression) : date.toInstant();
    }

    static void bound(Map<String, Object> range, String operator, Object value) {
        if (value instanceof Instant) {
            range.put(operator, value.toString());
            range.put("format", DATE_FORMAT);
        } else {
            range.put(operator, value);
        }
    }

    private static ZonedDateTime date(Expression expression, Instant now) throws SQLException {
        if (expression instanceof Function) {
            Function function = (Function) expression;
            if ("NOW".equalsIgnoreCase(SqlSupport.identifier(function.getName()))) {
                if (SqlQuery.hasFunctionModifiers(function) || function.isAllColumns()
                        || function.getParameters() != null && !function.getParameters().isEmpty()) {
                    throw invalid("NOW() takes no arguments");
                }
                return now.atZone(ZoneOffset.UTC);
            }
        }
        if (expression instanceof Addition || expression instanceof Subtraction) {
            BinaryExpression arithmetic = (BinaryExpression) expression;
            ZonedDateTime left = date(unwrap(arithmetic.getLeftExpression()), now);
            Expression right = unwrap(arithmetic.getRightExpression());
            if (left != null) {
                if (!(right instanceof IntervalExpression)) {
                    throw invalid("date arithmetic requires an INTERVAL");
                }
                return apply(left, (IntervalExpression) right, expression instanceof Subtraction ? -1 : 1);
            }
            if (expression instanceof Addition && unwrap(arithmetic.getLeftExpression()) instanceof IntervalExpression) {
                ZonedDateTime rightDate = date(right, now);
                if (rightDate != null) {
                    return apply(rightDate, (IntervalExpression) unwrap(arithmetic.getLeftExpression()), 1);
                }
            }
        }
        return null;
    }

    private static Expression unwrap(Expression expression) {
        while (expression instanceof Parenthesis) {
            expression = ((Parenthesis) expression).getExpression();
        }
        return expression;
    }

    private static ZonedDateTime apply(ZonedDateTime date, IntervalExpression interval, int sign) throws SQLException {
        String type = interval.getIntervalType();
        String[] qualifiers = type == null ? new String[0] : type.toUpperCase(Locale.ROOT).split("_TO_");
        Unit first = qualifiers.length == 0 ? null : Unit.parse(qualifiers[0]);
        Unit last = qualifiers.length == 2 ? Unit.parse(qualifiers[1]) : first;
        if (first == null || last == null || qualifiers.length > 2 || first.ordinal() > last.ordinal()
                || (first.ordinal() < Unit.DAY.ordinal()) != (last.ordinal() < Unit.DAY.ordinal())) {
            throw invalid("unsupported INTERVAL qualifier: " + type);
        }
        String raw = interval.getParameter();
        if (interval.getExpression() != null) {
            raw = String.valueOf(SqlSupport.literal(interval.getExpression()));
        } else if (raw != null && raw.length() >= 2 && raw.startsWith("'") && raw.endsWith("'")) {
            raw = raw.substring(1, raw.length() - 1);
        }
        if (raw == null) {
            throw invalid("INTERVAL requires a value");
        }
        raw = raw.trim();
        if (raw.startsWith("-") || raw.startsWith("+")) {
            sign *= raw.startsWith("-") ? -1 : 1;
            raw = raw.substring(1);
        }
        StringBuilder pattern = new StringBuilder();
        Unit[] units = Unit.values();
        for (int index = first.ordinal(); index <= last.ordinal(); index++) {
            Unit unit = units[index];
            if (index > first.ordinal()) {
                pattern.append(unit.separator);
            }
            pattern.append(unit == Unit.SECOND ? "([0-9]+(?:\\.[0-9]{1,9})?)" : "([0-9]+)");
        }
        Matcher components = Pattern.compile(pattern.toString()).matcher(raw);
        if (!components.matches()) {
            throw invalid("invalid INTERVAL value for " + type);
        }
        try {
            if (first == Unit.YEAR && last == Unit.MONTH) {
                long months = Math.addExact(Math.multiplyExact(Long.parseLong(components.group(1)), 12),
                        Long.parseLong(components.group(2)));
                return date.plusMonths(Math.multiplyExact(sign, months));
            }
            for (int index = first.ordinal(); index <= last.ordinal(); index++) {
                Unit unit = units[index];
                String part = components.group(index - first.ordinal() + 1);
                if (unit == Unit.SECOND) {
                    BigDecimal seconds = new BigDecimal(part).multiply(BigDecimal.valueOf(sign));
                    long whole = seconds.toBigInteger().longValueExact();
                    long nanos = seconds.subtract(BigDecimal.valueOf(whole)).movePointRight(9).longValueExact();
                    date = date.plusSeconds(whole).plusNanos(nanos);
                } else {
                    date = date.plus(Math.multiplyExact(sign, Long.parseLong(part)), unit.chronoUnit);
                }
            }
            return date;
        } catch (DateTimeException | ArithmeticException | NumberFormatException error) {
            throw new SQLSyntaxErrorException("INTERVAL is out of range", "22007", error);
        }
    }

    private static SQLSyntaxErrorException invalid(String message) {
        return new SQLSyntaxErrorException(message, "22007");
    }

    private enum Unit {
        YEAR(ChronoUnit.YEARS, ""), MONTH(ChronoUnit.MONTHS, "-"), DAY(ChronoUnit.DAYS, ""),
        HOUR(ChronoUnit.HOURS, "\\s+"), MINUTE(ChronoUnit.MINUTES, ":"), SECOND(ChronoUnit.SECONDS, ":");

        private final ChronoUnit chronoUnit;
        private final String separator;

        Unit(ChronoUnit chronoUnit, String separator) {
            this.chronoUnit = chronoUnit;
            this.separator = separator;
        }

        static Unit parse(String value) {
            String name = value.toUpperCase(Locale.ROOT);
            if (name.endsWith("S")) {
                name = name.substring(0, name.length() - 1);
            }
            for (Unit unit : values()) {
                if (unit.name().equals(name)) {
                    return unit;
                }
            }
            return null;
        }
    }
}
