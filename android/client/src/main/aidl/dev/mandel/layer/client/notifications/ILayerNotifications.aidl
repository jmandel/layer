package dev.mandel.layer.client.notifications;
interface ILayerNotifications {
    int version();
    String replace(long generation, String subscriptionsJson);
    String drain(int limit);
    String ack(String eventIdsJson);
    String recent(String packageName, int limit);
}
