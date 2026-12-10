package com.lambda.investing;

import org.springframework.context.support.ClassPathXmlApplicationContext;

public final class App {
    private App() {
    }

    public static void main(String[] args) {
        System.setProperty("user.timezone", "GMT");
        if (System.getProperty("log.appName") == null) {
            System.setProperty("log.appName", "FixEngine");
        }
        String[] configurationFiles = args.length == 0
                ? new String[]{"classpath:beans.xml"} : args;
        new ClassPathXmlApplicationContext(configurationFiles);
    }
}
