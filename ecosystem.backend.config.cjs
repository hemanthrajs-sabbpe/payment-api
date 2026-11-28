module.exports = {
  apps: [{
    name: 'payment-api-backend',
    cwd: '/home/sabbpedepuser/payment-api-deployment/backend',
    script: '/usr/lib/jvm/java-21-openjdk-21.0.12.1.1-1.2.el9_8.x86_64/bin/java',
    args: ['-jar', 'payment-api-0.0.1-SNAPSHOT.jar']
  }]
};
