package com.evan.greennote.distributed.id.generator.biz.core.common;

import com.evan.greennote.distributed.id.generator.biz.constant.Constants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.util.SystemPropertyUtils;

import java.io.IOException;
import java.util.Properties;

public class PropertyFactory {
    private static final Logger logger = LoggerFactory.getLogger(PropertyFactory.class);
    private static final Properties prop = new Properties();
    static {
        try {
            prop.load(PropertyFactory.class.getClassLoader().getResourceAsStream("leaf.properties"));
            // Leaf loads this file directly, outside Spring Boot's configuration binding.
            if (Boolean.parseBoolean(prop.getProperty(Constants.LEAF_SEGMENT_ENABLE, "true"))) {
                for (String key : new String[]{Constants.LEAF_JDBC_USERNAME, Constants.LEAF_JDBC_PASSWORD}) {
                    prop.setProperty(key, SystemPropertyUtils.resolvePlaceholders(prop.getProperty(key)));
                }
            }
        } catch (IOException e) {
            logger.warn("Load Properties Ex", e);
        }
    }
    public static Properties getProperties() {
        return prop;
    }
}
