package dev.mandel.layer.client.notifications;
interface ILayerNotifications {
    int version();
    String replace(long generation, String subscriptionsJson);
    String drain(int limit);
    String ack(String eventIdsJson);
    String recent(String packageName, int limit);
    String reply(String packageName, String notificationKey, String contentHash, String actionId, String text);
    String act(String packageName, String notificationKey, String contentHash, String actionId);
    String dismiss(String packageName, String notificationKey);
}
