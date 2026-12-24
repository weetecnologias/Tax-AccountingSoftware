package com.taxpilot.security;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.UUID;

import javax.sql.DataSource;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/**
 * Binds every connection to the caller's firm on checkout. With a firm, the session switches to the restricted role
 * taxpilot_app and PostgreSQL row-level security hides all other firms; without one it runs as the owner.
 * Both settings are written on every checkout, so nothing carries over between requests in the pool.
 */
public class TenantDataSource extends DelegatingDataSource {

    public TenantDataSource(DataSource target) {
        super(target);
    }

    @Override
    public Connection getConnection() throws SQLException {
        Connection c = super.getConnection();
        UUID org = TenantContext.organisationId();
        try (PreparedStatement ps = c.prepareStatement(
                "select set_config('role', ?, false), set_config('app.org_id', ?, false)")) {
            ps.setString(1, org == null ? "none" : "taxpilot_app");
            ps.setString(2, org == null ? "" : org.toString());
            ps.execute();
            return c;
        } catch (SQLException | RuntimeException e) {
            c.close();
            throw e;
        }
    }

    @Configuration
    static class Config {
        @Bean
        static BeanPostProcessor tenantDataSourceWrapper() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    return bean instanceof DataSource ds && !(bean instanceof TenantDataSource)
                            ? new TenantDataSource(ds) : bean;
                }
            };
        }
    }
}
