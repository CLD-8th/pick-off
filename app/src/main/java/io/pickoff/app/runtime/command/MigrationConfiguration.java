package io.pickoff.app.runtime.command;

import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.annotation.Import;

/** migrate의 진입점에서 명시적으로 등록한다. */
@ImportAutoConfiguration(DataSourceAutoConfiguration.class)
@Import(MigrationCommand.class)
public class MigrationConfiguration {}
